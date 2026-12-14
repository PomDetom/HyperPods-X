package com.hyper.podsrx.hook;

import android.app.Activity;
import android.app.Dialog;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Reuses the ROM's AirPods controller only for a signed request for the bound device. */
final class NativeAirPodsDialogAdapter {
    private static final String APP="com.hyper.podsrx";
    private static final Set<ClassLoader> installed=Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<String> reported=Collections.synchronizedSet(new HashSet<>());
    private static final ThreadLocal<Intent> creating=new ThreadLocal<>();
    private static final String ADOPTED="hyperpods_adopted";
    private static final String AIRPODS_CONTROLLER="com.android.bluetooth.ble.app.fastconnect.airpods.MiuiAirPodsFastConnectController";
    private static final int DISMISSING=1,WAITING=2,FINISH=3,EXIT_MS=320;
    private static final int MSG_CLOSE_DIALOG=6;
    private static final int CONNECT_FAIL_SHOW_ISLAND=10007; // AirpodsConstants.MSG_CONNECT_FAIL_SHOW_ISLAND
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static final Map<Activity,Integer> closing=Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Activity,BroadcastReceiver> lidWatchers=Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Activity,Runnable> stateWatchers=Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Activity,PopupConnection> connections=new WeakHashMap<>();
    private static final Handler dismissHandler=new Handler(Looper.getMainLooper());
    private static final Set<Activity> dismissActivities=Collections.newSetFromMap(new WeakHashMap<>());
    private static boolean cleanupRegistered;

    private static void prepareCleanup() {
        if(cleanupRegistered)return;
        cleanupRegistered=true;
        ReloadLifecycle.add(()->{
            dismissHandler.removeCallbacksAndMessages(null);
            main.removeCallbacksAndMessages(null);
            // A live popup does not receive onActivityCreated again in the new
            // generation. Finish only signed module popups whose timer we owned.
            for(Activity activity:new ArrayList<>(dismissActivities))finishModulePopup(activity);
            dismissActivities.clear();
            for(Activity activity:new ArrayList<>(lidWatchers.keySet()))stopFollowingLid(activity);
            for(Activity activity:new ArrayList<>(stateWatchers.keySet()))stopWatchingState(activity);
            for(PopupConnection connection:new ArrayList<>(connections.values()))connection.close();
            connections.clear();
            closing.clear();
            installed.clear();
            reported.clear();
            creating.remove();
        });
    }

    static void install(HyperPodsModule module, Activity activity, SharedPreferences preferences, SharedPreferences config) throws Exception {
        if(!ReloadLifecycle.isActive())return;
        prepareCleanup();
        if(!activity.getClass().getName().equals(PopupDriver.DIALOG))return;
        ClassLoader loader=activity.getClass().getClassLoader();
        if(installed.contains(loader))return;
        Class<?> controller=Class.forName("com.android.bluetooth.ble.app.fastconnect.airpods.MiuiAirPodsFastConnectController",false,loader);
        Class<?> info=Class.forName("com.android.bluetooth.ble.app.fastconnect.airpods.AirPodsInfo",false,loader);
        // Resolve every hook target before installing the first interceptor. A missing
        // method on another ROM must not leave a partly installed set of adapters.
        Method create=controller.getDeclaredMethod("onActivityCreate");
        Method status=info.getDeclaredMethod("buildPodsStatus",String.class);
        Method state=controller.getDeclaredMethod("getAirPodsState",String.class);
        Method parameters=controller.getDeclaredMethod("initParameter");
        Method detail=controller.getDeclaredMethod("setConnectSuccessLayoutDetail",View.class);
        detail.setAccessible(true);
        Method connecting=controller.getDeclaredMethod("setConnectLessLayout",View.class,int.class,int.class);
        Method pair=controller.getDeclaredMethod("startPairAndConnectLocal",long.class,boolean.class,boolean.class);
        Method finish=Activity.class.getDeclaredMethod("finish");
        Method notifyFront=null;
        Method sendDelay=null;
        try {
            notifyFront=controller.getDeclaredMethod("notifyActivityIsFront",long.class,boolean.class);
            sendDelay=controller.getDeclaredMethod("sendMessageDelay",int.class,int.class,long.class);
        } catch(NoSuchMethodException error) { report("romTimerGuard",error); }
        Method destroy=null;
        Field baseRunning=null;
        try { destroy=activity.getClass().getDeclaredMethod("onDestroy"); baseRunning=field(activity,"mBaseRunning"); }
        catch(NoSuchMethodException | NoSuchFieldException error) { report("keepWarm",error); }
        for(String setter:new String[]{"setDevice","setDeviceModel"})info.getMethod(setter,String.class);
        for(String setter:new String[]{"setConnectState","setLeftBattery","setRightBattery","setBoxBattery","setChargingState","setWearType"})
            info.getMethod(setter,int.class);
        module.hook(create).intercept(chain->{
            if(!ReloadLifecycle.isActive())return chain.proceed();
            Intent request;
            Activity ownerActivity = null;
            try {
                ownerActivity=(Activity)field(chain.getThisObject(),"mActivityContext").get(chain.getThisObject());
                if(preferences instanceof HubReader)((HubReader)preferences).pull();
                Intent launch=ownerActivity.getIntent();
                if(isModuleRequest(launch)){
                    request=request(chain.getThisObject(),preferences);
                }else if(managesLidPopup(launch.getStringExtra("headset_addresses"),preferences,config)){
                    if(!canAdopt(ownerActivity,config)){
                        DiagnosticLog.i("HyperPods-X","Skipped ROM AirPods dialog outside its allowed desktop route");
                        release(ownerActivity);
                        return create.getReturnType()==boolean.class?false:null;
                    }
                    request=adopt(launch,preferences);
                }else{
                    request=null;
                }
            } catch(Exception | LinkageError error) {
                report("adopt",error);
                request=null;
            }
            if(request==null)return chain.proceed();
            if(!request.getBooleanExtra("hyperpods_preview",false)){
                request.putExtra("native_connected",PopupConnection.mediaOutputPresent(ownerActivity,
                    request.getStringExtra("headset_addresses")));
            }
            creating.set(request);
            try {
                Object result=chain.proceed();
                if(!ReloadLifecycle.isActive())return result;
                try {
                    Object owner=chain.getThisObject();
                    // The native layout also represents BLE battery data while audio is disconnected.
                    field(owner,"mDialogConnectState").setInt(owner,3);
                    field(owner,"mHasRunSuccessAnimation").setBoolean(owner,true);
                    field(owner,"mCanRunSuccessAnimation").setBoolean(owner,true);
                    Object animation=field(owner,"mLocalResource").get(owner);
                    animation.getClass().getMethod("setAlphaAnimationState",int.class,ViewGroup.class).invoke(animation,2,null);
                    View root=(View)field(owner,"mView").get(owner);
                    Method modify=controller.getDeclaredMethod("modifyView",View.class,int.class,int.class,String.class);
                    modify.setAccessible(true);
                    modify.invoke(owner,root,3,0,request.getStringExtra("device_name_over_write"));
                    if(ownerActivity!=null){
                        watchState(ownerActivity,owner,detail,request,preferences);
                        autoDismiss(ownerActivity);
                        if(!request.getBooleanExtra("hyperpods_preview",false)){
                            PopupConnection previous=connections.remove(ownerActivity);
                            if(previous!=null)previous.close();
                            PopupConnection connection=new PopupConnection(ownerActivity,request,preferences);
                            connections.put(ownerActivity,connection);
                            connection.attach(root);
                        }
                    }
                } catch(Exception | LinkageError error) { report("onActivityCreate",error); }
                return result;
            } finally { creating.remove(); }
        });
        module.hook(status).intercept(chain->{
            Object result=chain.proceed();
            if(!ReloadLifecycle.isActive())return result;
            Intent request=creating.get();
            try { if(request!=null)populate(result,request,preferences); }
            catch(Exception | LinkageError error) { report("buildPodsStatus",error); }
            return result;
        });
        module.hook(state).intercept(chain->{
            Object result=chain.proceed();
            if(!ReloadLifecycle.isActive())return result;
            try {
                Intent request=request(chain.getThisObject(),preferences);
                if(request!=null){
                    int mask=value(request,preferences,"charging",0);
                    return new String[]{level(request,preferences,"left"),level(request,preferences,"right"),level(request,preferences,"box"),
                            "false","false",String.valueOf((mask&1)!=0),String.valueOf((mask&2)!=0),String.valueOf((mask&4)!=0),
                            request.getStringExtra("headset_addresses"),connected(request)?"2":"0",headset(request,preferences).name};
                }
            } catch(Exception | LinkageError error) { report("getAirPodsState",error); }
            return result;
        });
        module.hook(parameters).intercept(chain->{
            Object result=chain.proceed();
            if(!ReloadLifecycle.isActive())return result;
            try {
                Intent request=Boolean.TRUE.equals(result)?request(chain.getThisObject(),preferences):null;
                if(request!=null){
                    Object owner=chain.getThisObject();
                    Activity host=(Activity)field(owner,"mActivityContext").get(owner);
                    HeadsetModels.Model headset=headset(request,preferences);
                    Context artwork=host.createPackageContext(APP,0);
                    Drawable buds=artwork.getDrawable(artwork.getResources().getIdentifier(headset.artwork+"_pair","drawable",APP));
                    Drawable box=artwork.getDrawable(artwork.getResources().getIdentifier(headset.artwork+"_case","drawable",APP));
                    Drawable[] icons=(Drawable[])field(owner,"mHeadsetIconDrawable").get(owner);
                    java.util.Arrays.fill(icons,buds);
                    field(owner,"mHeadsetBoxIconDrawable").set(owner,box);
                    DiagnosticLog.i("HyperPods-X","Native AirPods dialog uses "+headset.name+" artwork");
                }
            } catch(Exception | LinkageError error) { report("initParameter",error); }
            return result;
        });
        // The ROM's service reports the headset's own HFP progress when the dialog binds, and while the
        // earbuds reconnect after leaving the case it redraws "connecting" over the module's battery
        // layout. The module's dialog shows the module's state; failure prompts still pass.
        module.hook(connecting).intercept(chain->{
            if(!ReloadLifecycle.isActive())return chain.proceed();
            try {
                if((int)chain.getArg(1)==2&&request(chain.getThisObject(),preferences)!=null)return false;
            } catch(Exception | LinkageError error) { report("setConnectLessLayout",error); }
            return chain.proceed();
        });
        module.hook(detail).intercept(chain->{
            Object result=chain.proceed();
            if(!ReloadLifecycle.isActive())return result;
            try {
                Object owner=chain.getThisObject();
                Intent request=request(owner,preferences);
                if(request!=null){
                    View root=(View)field(owner,"mView").get(owner);
                    applyDetailViews(root,request,preferences);
                    PopupConnection connection=connections.get(field(owner,"mActivityContext").get(owner));
                    if(connection!=null)connection.render();
                }
            } catch(Exception | LinkageError error) { report("setConnectSuccessLayoutDetail",error); }
            return result;
        });
        // Keep the ROM connection callback only when automatic connection is enabled.
        // A preview and an explicitly disabled auto-connect setting remain presentation-only.
        module.hook(pair).intercept(chain->{
            Intent request=request(chain.getThisObject(),preferences);
            if(request==null){
                try {
                    Object owner=field(chain.getThisObject(),"mActivityContext").get(chain.getThisObject());
                    if(owner instanceof Activity){
                        String address=((Activity)owner).getIntent().getStringExtra("headset_addresses");
                        if(address!=null&&address.equalsIgnoreCase(preferences.getString("address",""))) return null;
                    }
                    return chain.proceed();
                } catch(Exception | LinkageError error) { report("pairBackgroundGuard",error); return null; }
            }
            boolean blocked=request.getBooleanExtra("hyperpods_preview",false)
                    || request.getBooleanExtra(ADOPTED,false)
                    || !appForeground(preferences)
                    || !preferences.getBoolean("auto_connect",true);
            if(!blocked){
                try {
                    Object popupContext=field(chain.getThisObject(),"mActivityContext").get(chain.getThisObject());
                    if(popupContext instanceof Context)
                        blocked=PopupDriver.hasCompetingBluetoothOutput((Context)popupContext, preferences.getString("address",""));
                } catch(Exception | LinkageError error) { report("pairRouteGuard",error); blocked=true; }
            }
            return blocked?null:chain.proceed();
        });
        // The ROM's timers and disconnect handling call finish() on the host Activity, which cuts the
        // dialog window's exit animation. Dismiss the dialog first so it slides out like a manual close.
        module.hook(finish).intercept(chain->{
            if(!ReloadLifecycle.isActive())return chain.proceed();
            Object owner=chain.getThisObject();
            if(owner instanceof Activity&&owner.getClass().getName().equals(PopupDriver.DIALOG)
                    &&slideOut((Activity)owner))return null;
            return chain.proceed();
        });
        if(notifyFront!=null){
            module.hook(notifyFront).intercept(chain->{
                if(!ReloadLifecycle.isActive())return chain.proceed();
                try {
                    if(request(chain.getThisObject(),preferences)!=null)return null;
                } catch(Exception | LinkageError error) { report("notifyActivityIsFront",error); }
                return chain.proceed();
            });
        }
        if(sendDelay!=null){
            module.hook(sendDelay).intercept(chain->{
                if(!ReloadLifecycle.isActive())return chain.proceed();
                try {
                    if((int)chain.getArg(0)==MSG_CLOSE_DIALOG&&request(chain.getThisObject(),preferences)!=null)return null;
                } catch(Exception | LinkageError error) { report("sendMessageDelay",error); }
                return chain.proceed();
            });
        }
        // The ROM exits this process whenever its dialog closes, so every lid open paid a cold start.
        // Its duplicate-dialog flag skips that exit; the bound device's dialog keeps the process warm.
        if(destroy!=null){
            Field warm=baseRunning;
            module.hook(destroy).intercept(chain->{
                if(!ReloadLifecycle.isActive())return chain.proceed();
                try {
                    Activity owner=(Activity)chain.getThisObject();
                    String address=owner.getIntent().getStringExtra("headset_addresses");
                    if(address!=null&&address.equalsIgnoreCase(preferences.getString("address","")))warm.setBoolean(owner,true);
                } catch(Exception | LinkageError error) { report("keepWarm",error); }
                return chain.proceed();
            });
        }
        installed.add(loader);
        DiagnosticLog.i("HyperPods-X","Native AirPods dialog adapter ready");
    }

    private static boolean appForeground(SharedPreferences preferences) {
        return preferences.getBoolean("app_foreground", false)
                && System.currentTimeMillis() - preferences.getLong("app_foreground_at", 0L) < 10_000L;
    }
    /** The ROM's "connecting"/"connection failed" island shares SystemUI's headset_wear_notification slot with ours. */
    static void suppressConnectToast(HyperPodsModule module,ClassLoader loader,SharedPreferences preferences,SharedPreferences config) throws Exception {
        Class<?> notification=Class.forName("com.android.bluetooth.ble.app.MiuiBluetoothNotification",false,loader);
        Method toast=notification.getDeclaredMethod("showConnectToastForAirPods",int.class,BluetoothDevice.class,int.class);
        module.hook(toast).intercept(chain->{
            if(!ReloadLifecycle.isActive())return chain.proceed();
            try {
                Object device=chain.getArg(1);
                if(device instanceof BluetoothDevice&&managesLidPopup(((BluetoothDevice)device).getAddress(),preferences,config)){
                    DiagnosticLog.i("HyperPods-X","Skipped the ROM's AirPods connection island for the bound device");
                    // The island queues a 10 s "connection failed" check right after this call; if the
                    // lid has closed by then it relaunches the dialog, so it goes with the island.
                    main.postDelayed(()->dropConnectFailCheck(loader),200);
                    return null;
                }
            } catch(Exception | LinkageError error) { report("showConnectToastForAirPods",error); }
            return chain.proceed();
        });
        DiagnosticLog.i("HyperPods-X","ROM AirPods connection island filter ready");
    }
    private static void dropConnectFailCheck(ClassLoader loader) {
        try {
            Class<?> helper=Class.forName("com.android.bluetooth.ble.app.fastconnect.airpods.MiuiAirPodsFastConnectHelper",false,loader);
            Field instance=helper.getDeclaredField("sInstance");
            instance.setAccessible(true);
            Object owner=instance.get(null);
            Object handler=owner==null?null:field(owner,"mHandler").get(owner);
            if(handler instanceof Handler)((Handler)handler).removeMessages(CONNECT_FAIL_SHOW_ISLAND);
        } catch(Exception | LinkageError error) { report("dropConnectFailCheck",error); }
    }
    private static boolean managesLidPopup(String address,SharedPreferences preferences,SharedPreferences config) {
        return preferences instanceof HubReader&&address!=null&&!address.isEmpty()&&address.equalsIgnoreCase(preferences.getString("address",""))
                &&config.getBoolean("popup_enabled",true);
    }

    private static boolean canAdopt(Activity activity,SharedPreferences config) {
        return activity.getSystemService(PowerManager.class).isInteractive()
                &&!activity.getSystemService(KeyguardManager.class).isKeyguardLocked()
                &&PopupDriver.foreground(activity).desktop();
    }

    /** A ROM dialog launched before the hub uses the same readings as the module's dialog. */
    private static Intent adopt(Intent request,SharedPreferences preferences) {
        for(String key:new String[]{"left","right","box","box_history","charging"})
            request.putExtra("native_"+key,preferences.getInt("native_"+key,key.equals("charging")?0:-1));
        String name=null;
        BluetoothDevice device=request.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE,BluetoothDevice.class);
        try { if(device!=null)name=device.getAlias(); } catch(SecurityException ignored) { }
        request.putExtra("device_name_over_write",name!=null?name:"AirPods");
        request.putExtra(ADOPTED,true);
        DiagnosticLog.i("HyperPods-X","Showing module state in the ROM's own AirPods dialog for the bound device");
        return request;
    }
    /** Returns true when finish() was replaced by a dialog dismissal that will finish the Activity itself. */
    private static boolean slideOut(Activity activity) {
        Integer state=closing.get(activity);
        if(state!=null) {
            // dismiss() reaches finish() through the dialog's dismiss listener; finish after the exit animation.
            if(state==DISMISSING){closing.put(activity,WAITING);main.postDelayed(()->release(activity),EXIT_MS);}
            return state!=FINISH;
        }
        try {
            Object controller=field(activity,"mFastConnectController").get(activity);
            if(controller==null||!AIRPODS_CONTROLLER.equals(controller.getClass().getName()))return false;
            Object alert=field(controller,"mAlert").get(controller);
            if(!(alert instanceof Dialog)||!((Dialog)alert).isShowing()||activity.isDestroyed())return false;
            closing.put(activity,DISMISSING);
            // Finish anyway if the dismissal never reaches finish().
            main.postDelayed(()->release(activity),EXIT_MS*3);
            main.post(()->{
                try { ((Dialog)alert).dismiss(); }
                catch(RuntimeException error){ release(activity); }
            });
            return true;
        } catch(Exception | LinkageError error) { report("slideOut",error); return false; }
    }
    private static void release(Activity activity) {
        Integer state=closing.get(activity);
        if(state!=null&&state==FINISH)return;
        closing.put(activity,FINISH);
        if(activity.isFinishing()||activity.isDestroyed())return;
        activity.overridePendingTransition(0,0);
        activity.finish();
    }
    /** The app reports a closed lid as it happens; the bound device's dialog leaves with it instead of on a timer. */
    static void followLid(Activity activity,SharedPreferences preferences) {
        if(!ReloadLifecycle.isActive())return;
        prepareCleanup();
        if(!activity.getClass().getName().equals(PopupDriver.DIALOG))return;
        try {
            String address=activity.getIntent().getStringExtra("headset_addresses");
            if(address==null||!address.equalsIgnoreCase(preferences.getString("address","")))return;
            BroadcastReceiver receiver=new BroadcastReceiver(){
                @Override public void onReceive(Context context,Intent intent){
                    if(LidWire.CLOSE_POPUP.equals(intent.getAction())&&!activity.isFinishing())activity.finish();
                }
            };
            // Sent by the hub in this package's main process, which shares this uid.
            activity.registerReceiver(receiver,new IntentFilter(LidWire.CLOSE_POPUP),null,main,Context.RECEIVER_NOT_EXPORTED);
            lidWatchers.put(activity,receiver);
        } catch(RuntimeException | LinkageError error) { report("followLid",error); }
    }
    static void stopFollowingLid(Activity activity) {
        stopWatchingState(activity);
        PopupConnection connection=connections.remove(activity);
        if(connection!=null)connection.close();
        dismissHandler.removeCallbacksAndMessages(activity);
        dismissActivities.remove(activity);
        BroadcastReceiver receiver=lidWatchers.remove(activity);
        if(receiver!=null)try{activity.unregisterReceiver(receiver);}catch(IllegalArgumentException ignored){}
    }

    private static void applyDetailViews(View root,Intent request,SharedPreferences preferences) {
        if(root==null)return;
        Context host=root.getContext();
        String[] keys={"left","right","box"};
        String[] ids={"textViewHeadsetLBatteryPercent","textViewHeadsetRBatteryPercent","textViewBoxBatteryPercent"};
        for(int i=0;i<keys.length;i++){
            TextView label=(TextView)find(root,host,ids[i]);
            int amount=i==2?boxLevel(request,preferences):value(request,preferences,keys[i],-1);
            boolean history=i==2&&!validLevel(value(request,preferences,"box",-1))&&validLevel(amount);
            if(label!=null)label.setText(validLevel(amount)?amount+"%"+(history?HookStrings.get(host, R.string.hook_previous_reading):""):"—");
        }
        TextView caption=(TextView)find(root,host,"textCharacters");
        if(caption!=null)caption.setText(request.getBooleanExtra("hyperpods_preview",false)?HookStrings.get(host, R.string.hook_popup_preview):connected(request)?HookStrings.get(host, R.string.hook_connected):HookStrings.get(host, R.string.hook_case_opened));
        for(String id:new String[]{"imageViewBoxLayout","textViewBoxBattery","textViewBoxBatteryPercent"}){
            View box=find(root,host,id);if(box!=null)box.setVisibility(View.VISIBLE);
        }
    }

    private static int[] renderedSnapshot(Intent request,SharedPreferences preferences) {
        return new int[] {
            value(request,preferences,"left",-1),
            value(request,preferences,"right",-1),
            boxLevel(request,preferences),
            value(request,preferences,"charging",0),
        };
    }

    private static void watchState(Activity activity,Object controller,Method detail,Intent request,SharedPreferences preferences) {
        stopWatchingState(activity);
        int[] last=renderedSnapshot(request,preferences);
        SharedPreferences.OnSharedPreferenceChangeListener listener=(prefs,key)->main.post(()->{
            if(!ReloadLifecycle.isActive()||activity.isFinishing()||activity.isDestroyed()){
                stopWatchingState(activity);
                return;
            }
            if(!preferences.getString("address","").equalsIgnoreCase(request.getStringExtra("headset_addresses"))){
                stopWatchingState(activity);
                finishModulePopup(activity);
                return;
            }
            int[] next=renderedSnapshot(request,preferences);
            if(java.util.Arrays.equals(last,next))return;
            System.arraycopy(next,0,last,0,next.length);
            try {
                View root=(View)field(controller,"mView").get(controller);
                if(root==null)return;
                creating.set(request);
                try { detail.invoke(controller,root); }
                finally { creating.remove(); }
            } catch(Exception | LinkageError error) {
                report("refreshDetail",error);
                try {
                    View root=(View)field(controller,"mView").get(controller);
                    applyDetailViews(root,request,preferences);
                } catch(Exception | LinkageError ignored) {}
            }
        });
        preferences.registerOnSharedPreferenceChangeListener(listener);
        stateWatchers.put(activity,()->preferences.unregisterOnSharedPreferenceChangeListener(listener));
    }

    private static void stopWatchingState(Activity activity) {
        Runnable unregister=stateWatchers.remove(activity);
        if(unregister!=null)try{unregister.run();}catch(RuntimeException ignored){}
    }
    static void autoDismiss(Activity activity) {
        if(!ReloadLifecycle.isActive())return;
        prepareCleanup();
        try {
            if(isModulePopup(activity)&&dismissActivities.add(activity))resetDismiss(activity,false);
        } catch(RuntimeException | LinkageError error) { report("autoDismiss",error); }
    }
    static void resetDismiss(Activity activity,boolean pending) {
        dismissHandler.removeCallbacksAndMessages(activity);
        if(!pending&&dismissActivities.contains(activity)){
            dismissHandler.postDelayed(()->{
                dismissActivities.remove(activity);
                if(ReloadLifecycle.isActive())finishModulePopup(activity);
            },activity,8000);
        }
    }
    private static boolean isModulePopup(Activity activity) {
        return activity.getClass().getName().equals(PopupDriver.DIALOG)
                &&(isModuleRequest(activity.getIntent())||activity.getIntent().getBooleanExtra(ADOPTED,false));
    }
    private static boolean isModuleRequest(Intent request) {
        PendingIntent token=request.getParcelableExtra("hyperpods_target",PendingIntent.class);
        return token!=null&&token.isImmutable()&&(APP.equals(token.getCreatorPackage())
                ||HubWire.HOST.equals(token.getCreatorPackage())&&token.getCreatorUid()==Process.myUid());
    }
    private static void finishModulePopup(Activity activity) {
        try {
            if(!activity.isFinishing()&&!activity.isDestroyed()&&isModulePopup(activity))activity.finish();
        } catch(RuntimeException | LinkageError error) { report("autoDismiss",error); }
    }
    private static Intent request(Object controller,SharedPreferences preferences) {
        if(!ReloadLifecycle.isActive())return null;
        try {
            Activity activity=(Activity)field(controller,"mActivityContext").get(controller);
            Intent request=activity.getIntent();
            boolean module=isModuleRequest(request)||request.getBooleanExtra(ADOPTED,false);
            String address=request.getStringExtra("headset_addresses");
            return module&&address!=null&&address.equalsIgnoreCase(preferences.getString("address",""))?request:null;
        } catch(Exception | LinkageError error) { report("request",error); return null; }
    }
    private static void report(String operation,Throwable error) {
        if(reported.add(operation))DiagnosticLog.w("HyperPods-X",
                "Native AirPods adapter skipped incompatible interface: "+operation,error);
    }
    private static int value(Intent request,SharedPreferences preferences,String key,int fallback){
        if(fresh(preferences)&&preferences.contains("native_"+key)){
            int live=preferences.getInt("native_"+key,fallback);
            if("charging".equals(key)||validLevel(live))return live;
        }
        return request.getIntExtra("native_"+key,fallback);
    }
    private static boolean fresh(SharedPreferences preferences){
        long age=System.currentTimeMillis()-preferences.getLong("updated",0);
        return age>=0&&age<15000;
    }
    private static boolean connected(Intent request){
        return request.getBooleanExtra("native_connected",false);
    }
    private static String level(Intent request,SharedPreferences preferences,String key){
        int value="box".equals(key)?boxLevel(request,preferences):value(request,preferences,key,-1);
        return validLevel(value)?String.valueOf(value):"-";
    }
    /** The module's launch names the product; the ROM's own launch for the bound device uses the published state. */
    private static HeadsetModels.Model headset(Intent request,SharedPreferences preferences){
        String model=request.hasExtra("hyperpods_model")?request.getStringExtra("hyperpods_model"):preferences.getString("panel_model","");
        int product=request.hasExtra("hyperpods_product")?request.getIntExtra("hyperpods_product",-1):preferences.getInt("panel_product",-1);
        return HeadsetModels.of(model,product);
    }
    private static boolean validLevel(int level){return level>=0&&level<=100;}
    private static int boxLevel(Intent request,SharedPreferences preferences){
        int current=value(request,preferences,"box",-1);
        int previous=value(request,preferences,"box_history",-1);
        return validLevel(current)?current:validLevel(previous)?previous:-1;
    }
    private static void populate(Object info,Intent request,SharedPreferences preferences)throws Exception{
        Class<?> type=info.getClass();
        type.getMethod("setDevice",String.class).invoke(info,request.getStringExtra("headset_addresses"));
        type.getMethod("setDeviceModel",String.class).invoke(info,headset(request,preferences).name);
        type.getMethod("setConnectState",int.class).invoke(info,connected(request)?2:0);
        type.getMethod("setLeftBattery",int.class).invoke(info,value(request,preferences,"left",-1));
        type.getMethod("setRightBattery",int.class).invoke(info,value(request,preferences,"right",-1));
        type.getMethod("setBoxBattery",int.class).invoke(info,boxLevel(request,preferences));
        type.getMethod("setChargingState",int.class).invoke(info,value(request,preferences,"charging",0));
        type.getMethod("setWearType",int.class).invoke(info,1);
    }
    private static Field field(Object owner,String name)throws Exception{
        for(Class<?> type=owner.getClass();type!=null;type=type.getSuperclass())try{
            Field field=type.getDeclaredField(name);field.setAccessible(true);return field;
        }catch(NoSuchFieldException ignored){}
        throw new NoSuchFieldException(name);
    }
    static View find(View root,Context context,String name){
        int id=context.getResources().getIdentifier(name,"id","com.xiaomi.bluetooth.sample.preloadedFeature");
        return id==0?null:root.findViewById(id);
    }
}
