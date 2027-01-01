package com.floatwindow.morebubblebutton;

import android.app.Notification;
import android.app.PendingIntent;
import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.net.Uri;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.UserHandle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewGroup.LayoutParams;
import android.view.ViewTreeObserver;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;

public class MoreBubbleHookModule extends XposedModule {
    private static final String TAG = "MoreBubbleModule";
    /** 编译标记：日志里能直接看出跑的是哪一版 */
    private static final String BUILD_TAG = "v1.70";
    private Object recentsViewInstance;
    private View bubbleButton;
    /** 第二行模式的容器（null = 跟随原按钮） */
    private static ViewGroup sSecondRow;
    private ClassLoader mLauncherClassLoader;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        sInstance = this;
        // 只用来确认模块真的进了进程：logcat -s MoreBubbleModule 之前看不到任何一行，
        // 说明 SystemUI 里要么没加载模块，要么热重载被拒（LSPosed 日志：refused to be hot reloaded）。
        xlog("module loaded: process=" + param.getProcessName()
                + " api=" + getApiVersion() + " build=" + BUILD_TAG);
    }


    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        if ("com.google.android.apps.nexuslauncher".equals(pkg)
                || "com.android.launcher3".equals(pkg)) {
            mLauncherClassLoader = param.getDefaultClassLoader();
            hookLauncher(param);
        } else if ("com.android.systemui".equals(pkg)) {
            // SystemUI 不支持热重载，只在首次加载时 hook
            if (!param.isFirstPackage()) return;
            ClassLoader cl = param.getDefaultClassLoader();
            hookSystemUi(cl);
        }
    }

    private ClassLoader mSystemUiClassLoader;
    /** SystemUI 的 Context：横屏判定与包名解析用 */
    private static android.content.Context sSystemUiContext;
    private static final Map<String, Long> sForcedBubbleKeys = new ConcurrentHashMap<>();
    private static final long FORCED_BUBBLE_GRACE_MS = 8000L;

    // 全屏转换期间屏蔽 overflow 加号的状态标志（不是时间窗）。
    //
    // 官方时序：展开时加号可见；收起动画期间图标列滑回贴边位置，加号仍保持可见，
    // updateOverflowVisibility 只在收起动画结束的回调里才把它置 GONE。正常收起时
    // 旁边有应用图标不显眼；全屏转换时应用图标被移除，只剩加号在贴边闪现约 1 秒。
    // 旧的时间窗方案 hook 的是 updateOverflow/getIconView 等调用方，等它们被调用时
    // 闪现已经发生，所以无效。
    //
    // 现在的做法：提交全屏转换前同步隐藏加号，并置此标志；hook
    // BubbleOverflow.setVisible 这一唯一可见性入口，标志期间 VISIBLE 写入一律改
    // GONE；下次 setExpanded(true) 时清标志，官方 animateExpansion 随即调用
    // updateOverflowVisibility 把加号恢复，标题栏加号功能不受影响。
    private static volatile boolean sSuppressOverflowPlus;

    private void hookSystemUi(ClassLoader cl) {
        Log.i(TAG, "Hooking SystemUI...");
        // 1. shouldShowBubbleButton: 让所有非前台通知显示气泡按钮
        try {
            Class<?> clazz = cl.loadClass(
                    "com.android.systemui.statusbar.notification.row.NotificationContentView");
            hook(clazz.getMethod("shouldShowBubbleButton")).intercept(chain -> {
                try {
                    Context ctx = null;
                    try { ctx = ((View) chain.getThisObject()).getContext(); } catch (Throwable ignored) {}
                    if (ctx != null && !ModuleSettings.isSystemUiBubbleEnabled(ctx)) return chain.proceed();
                } catch (Throwable ignored) {}
                boolean original = (boolean) chain.proceed();
                if (original) return true;
                try {
                    Object contentView = chain.getThisObject();
                    Object row = getFieldSystemUi(contentView, "mContainingNotification");
                    if (row == null) return true;
                    Object adapter = getFieldSystemUi(row, "mEntryAdapter");
                    if (adapter == null) return true;
                    Object sbn = invokeSystemUi(adapter, "getSbn");
                    if (sbn == null) return true;
                    Notification notif = (Notification) invokeSystemUi(sbn, "getNotification");
                    if (notif == null) return true;
                    if ((notif.flags & 0x40) != 0) return false;
                    String pkg = (String) sbn.getClass().getMethod("getPackageName").invoke(sbn);
                    Context viewCtx = ((View) contentView).getContext();
                    if (pkg == null || viewCtx.getPackageManager().getLaunchIntentForPackage(pkg) == null) return false;
                    return true;
                } catch (Throwable t) { return true; }
            });
            Log.i(TAG, "Hooked shouldShowBubbleButton OK");
        } catch (Throwable t) { Log.e(TAG, "Hook shouldShowBubbleButton: " + t.getMessage()); }

        // 2. injectBubbleMetadata at bind time
        try {
            Class<?> binderClass = cl.loadClass(
                    "com.android.systemui.statusbar.notification.collection.inflation.NotificationRowBinderImpl");
            java.lang.reflect.Method target = null;
            for (java.lang.reflect.Method m : binderClass.getDeclaredMethods()) {
                if (m.getParameterCount() >= 3 && m.getParameterTypes()[2].getName().contains("ExpandableNotificationRow")) {
                    target = m;
                    break;
                }
            }
            if (target != null) {
                hook(target).intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        Object row = chain.getArg(2);
                        if (row == null) return result;
                        Object entry = getFieldSystemUi(row, "mEntry");
                        if (entry == null) return result;
                        Object sbn = getFieldSystemUi(entry, "mSbn");
                        if (sbn == null) return result;
                        Notification notif = (Notification) invokeSystemUi(sbn, "getNotification");
                        if (notif == null) return result;
                        if ((notif.flags & 0x40) != 0) return result;
                        if (notif.contentIntent == null) return result;
                        injectBubbleMetadata(entry, notif);
                    } catch (Throwable t) { Log.w(TAG, "bindRow meta inject: " + t.getMessage()); }
                    return result;
                });
                Log.i(TAG, "Hooked NotificationRowBinderImpl OK");
            }
        } catch (Throwable t) { Log.e(TAG, "Hook RowBinder: " + t.getMessage()); }

        // 3. BubblesManager.expandStackAndSelectBubble - 拦截系统点击调用
        try {
            Class<?> bubblesCls = cl.loadClass("com.android.systemui.wmshell.BubblesManager");
            java.lang.reflect.Method expand = null;
            for (java.lang.reflect.Method m : bubblesCls.getDeclaredMethods()) {
                if (m.getName().equals("expandStackAndSelectBubble")
                        && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].getName().contains("NotificationEntry")) {
                    expand = m;
                    break;
                }
            }
            if (expand != null) {
                hook(expand).intercept(chain -> {
                    try {
                        Object entry = chain.getArg(0);
                        if (entry != null) {
                            Object sbn = getFieldSystemUi(entry, "mSbn");
                            Notification notif = sbn != null ? (Notification) invokeSystemUi(sbn, "getNotification") : null;
                            if (notif != null && (notif.flags & 0x40) == 0 && notif.contentIntent != null) {
                                expandAppBubbleFromNotification(chain.getThisObject(), entry, "expand guard");
                                return null;
                            }
                        }
                    } catch (Throwable t) { Log.w(TAG, "expand guard: " + t.getMessage()); }
                    return chain.proceed();
                });
                Log.i(TAG, "Hooked BubblesManager.expandStackAndSelectBubble OK");
            } else {
                Log.w(TAG, "BubblesManager.expandStackAndSelectBubble(NotificationEntry) not found");
            }
        } catch (Throwable t) { Log.w(TAG, "Hook BubblesManager: " + t.getMessage()); }

        // 4. BubblesManager.onUserChangedBubble - 非 bubble 通知首次点击走这里，原生只折叠 shade。
        try {
            Class<?> bubblesCls = cl.loadClass("com.android.systemui.wmshell.BubblesManager");
            java.lang.reflect.Method onUserChanged = null;
            for (java.lang.reflect.Method m : bubblesCls.getDeclaredMethods()) {
                if (m.getName().equals("onUserChangedBubble")
                        && m.getParameterCount() == 2
                        && m.getParameterTypes()[0].getName().contains("NotificationEntry")
                        && m.getParameterTypes()[1] == boolean.class) {
                    onUserChanged = m;
                    break;
                }
            }
            if (onUserChanged != null) {
                hook(onUserChanged).intercept(chain -> {
                    // 必须先放行原方法：它负责把通知标记为可气泡（Notification.flags |= FLAG_BUBBLE）、
                    // channel.setAllowBubbles(true)、必要时 setBubblesAllowed()，并折叠 shade。
                    // 这些是气泡能被系统接受、不会立刻被清掉的前置条件，跳过会导致小窗一闪即灭。
                    Object result = chain.proceed();
                    try {
                        boolean enabled = (boolean) chain.getArg(1);
                        Object entry = chain.getArg(0);
                        if (enabled && entry != null) {
                            expandAppBubbleFromNotification(chain.getThisObject(), entry, "user change");
                        }
                    } catch (Throwable t) { Log.w(TAG, "user change bubble: " + t.getMessage()); }
                    return result;
                });
                Log.i(TAG, "Hooked BubblesManager.onUserChangedBubble OK");
            } else {
                Log.w(TAG, "BubblesManager.onUserChangedBubble(NotificationEntry, boolean) not found");
            }
        } catch (Throwable t) { Log.w(TAG, "Hook onUserChangedBubble: " + t.getMessage()); }

        // 5. dismissBubbleWithKey guard - 防止刚强制创建的气泡被 Ranking/Channel 立刻移除。
        try {
            Class<?> dataCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleData");
            for (java.lang.reflect.Method dm : dataCls.getDeclaredMethods()) {
                if (dm.getName().equals("dismissBubbleWithKey")
                        && dm.getParameterCount() >= 2
                        && dm.getParameterTypes()[0] == int.class
                        && dm.getParameterTypes()[dm.getParameterCount() - 1] == String.class) {
                    final int keyArgIndex = dm.getParameterCount() - 1;
                    hook(dm).intercept(chain -> {
                        try {
                            int reason = (int) chain.getArg(0);
                            String key = (String) chain.getArg(keyArgIndex);
                            if ((reason == 4 || reason == 7 || reason == 14) && isRecentlyForcedBubble(key)) {
                                Log.i(TAG, "keep forced bubble: skip dismiss reason=" + reason + " key=" + key);
                                return null;
                            }
                        } catch (Throwable t) { Log.w(TAG, "dismiss guard: " + t.getMessage()); }
                        return chain.proceed();
                    });
                }
            }
            Log.i(TAG, "Hooked BubbleData.dismissBubbleWithKey OK");
        } catch (Throwable t) { Log.w(TAG, "Hook dismiss guard: " + t.getMessage()); }

        // 6. setSelectedBubbleInternal guard
        try {
            Class<?> dataCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleData");
            java.lang.reflect.Method m = findMethodSystemUi(dataCls, "setSelectedBubbleInternal");
            if (m != null) {
                hook(m).intercept(chain -> {
                    try {
                        Object provider = chain.getArg(0);
                        Object bubbleData = chain.getThisObject();
                        if (provider != null && provider.getClass().getName().endsWith("BubbleEntry")) {
                            java.lang.reflect.Field f = findFieldSystemUi(bubbleData.getClass(), "mBubbles");
                            if (f != null) {
                                f.setAccessible(true);
                                java.util.List list = (java.util.List) f.get(bubbleData);
                                if (list != null && !list.contains(provider)) {
                                    list.add(provider);
                                    Log.i(TAG, "BubbleData.mBubbles forcibly added BubbleEntry");
                                }
                            }
                        }
                    } catch (Throwable t) { Log.w(TAG, "select guard: " + t.getMessage()); }
                    return chain.proceed();
                });
                Log.i(TAG, "Hooked setSelectedBubbleInternal OK");
            }
        } catch (Throwable t) { Log.w(TAG, "Hook select guard: " + t.getMessage()); }

        // 7. 改造气泡小窗底部「管理」按钮 (Android 17 BubbleExpandedView)：
        //    不再屏蔽管理按钮，而是把它改造为两种动作按钮——
        //    官方 mManageButton 一颗按钮切成左右两半：左半「关闭小窗」（收起气泡，不删除），
        //    右半「展开小窗」（moveTaskViewToFullscreen 反射链）。只改这一颗 View 自己。
        //    官方 updateManageButtonIfExists 每次调用都会 inflate -> addView -> setVisibility
        //    -> setOnClickListener -> post，因此 proceed 之后 mManageButton 已在 this 的 child 列表里，
        //    可直接读取并重设；背景与点击都在这一颗 View 上完成。
        try {
            Class<?> bevCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleExpandedView");
            hook(bevCls.getMethod("updateManageButtonIfExists")).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    java.lang.reflect.Field f = bevCls.getDeclaredField("mManageButton");
                    f.setAccessible(true);
                    Object btn = f.get(chain.getThisObject());
                    if (btn instanceof View) {
                        // 只改官方这一颗按钮：它的位移与裁剪就是官方行为，不存在同步问题。
                        applyCornerButtonActions(chain.getThisObject(), (View) btn);
                    } else {
                        Log.i(TAG, "corner action: mManageButton not a View; skipped");
                    }
                } catch (Throwable t) {
                    Log.i(TAG, "corner action install: " + t.getMessage(), t);
                }
                return result;
            });
            Log.i(TAG, "Hooked BubbleExpandedView.updateManageButtonIfExists (corner buttons) OK");
        } catch (Throwable t) { Log.e(TAG, "Hook manage button: " + t.getMessage()); }

        // 8. 全屏转换期间屏蔽 overflow 加号：堵在 setVisible 这一唯一入口上。
        //    标志由 expandBubbleFullscreen 在提交转换前置位、同步隐藏加号；
        //    这里只负责拦截转换中途任何把加号重新置为 VISIBLE 的写入。
        //    setExpanded(true) 时清标志，官方 animateExpansion 内的
        //    updateOverflowVisibility 随即恢复加号，平时功能完整保留。
        try {
            Class<?> overflowCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleOverflow");
            Method setVisible = findMethodSystemUi(overflowCls, "setVisible", int.class);
            if (setVisible != null) {
                hook(setVisible).intercept(chain -> {
                    Object arg = chain.getArg(0);
                    if (sSuppressOverflowPlus && arg instanceof Integer
                            && (Integer) arg == View.VISIBLE) {
                        xlog("overflow plus: VISIBLE write suppressed during fullscreen conversion");
                        return chain.proceed(new Object[]{View.GONE});
                    }
                    return chain.proceed();
                });
                Log.i(TAG, "Hooked BubbleOverflow.setVisible (suppress plus during fullscreen) OK");
            } else {
                Log.w(TAG, "BubbleOverflow.setVisible(int) not found");
            }

            Class<?> stackCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleStackView");
            Method setExpanded = findMethodSystemUi(stackCls, "setExpanded", boolean.class);
            if (setExpanded != null) {
                hook(setExpanded).intercept(chain -> {
                    if (Boolean.TRUE.equals(chain.getArg(0)) && sSuppressOverflowPlus) {
                        sSuppressOverflowPlus = false;
                        xlog("overflow plus: suppression cleared on setExpanded(true)");
                    }
                    return chain.proceed();
                });
                Log.i(TAG, "Hooked BubbleStackView.setExpanded (clear plus suppression) OK");
            } else {
                Log.w(TAG, "BubbleStackView.setExpanded(boolean) not found");
            }
        } catch (Throwable t) { Log.w(TAG, "Hook overflow plus suppression: " + t.getMessage()); }

        // 9. 气泡展开时顶部应用图标闪没一两帧。1.60 假设重加后被置 INVISIBLE、
        //    恢复可见性即可，真机证伪：录屏里同时有左上角飞入的小图标和图标行
        //    图标，行内图标消失后小图标飞到行内位置。DEX 实证（SystemUI
        //    classes3）：Bubble.mIconView 只在 updateViewInfo 未 inflated 时赋值
        //    一次，不存在视图替换；真凶是 onBubbleViewsReady 无条件再次
        //    addBubble——addBubble 先把图标 translationX 重置到堆叠位置、
        //    removeViewNoAnimation 后 addViewInternal 重加，触发
        //    ExpandedAnimationController.onChildAdded 的弹簧飞入（起点偏离终点
        //    4 个气泡尺寸），于是已就位的行内图标被拽回左上角重新飞入，行内
        //    空缺一两帧。修复：展开态下图标已在容器中且可见时，跳过这次冗余
        //    重加（监听器/badge 首次加入已设置），只补 requestUpdate 刷新布局；
        //    非展开态保留 1.60 的可见性恢复兜底。新气泡首次加入不受影响。
        try {
            Class<?> stackCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleStackView");
            Class<?> bubbleCls = cl.loadClass("com.android.wm.shell.bubbles.Bubble");
            Method addBubble = findMethodSystemUi(stackCls, "addBubble", bubbleCls);
            if (addBubble != null) {
                // 第五轮：1.63 真机完整日志定性——同应用气泡被重建，第二次
                // addBubble 的是新 Bubble 实例+新 iconView（parent=false），
                // 容器里旧图标已停在图标行终点（tx=490 ty=207）；1.63 snap
                // 用 getExpandedBubbleXY 槽位坐标把新图标停到 tx=371，随后
                // 官方又移到 489，旧图标移除与新图标就位不同帧/不同位置，
                // 行内空缺跳动。修复：登记每次 addBubble 的图标->包名/key，
                // 展开态新图标加入时 snap 优先对齐容器中现存同排图标坐标，
                // 同包名旧图标在新图标就位同一帧隐藏。
                final java.util.Map<View, String> iconOwner =
                        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
                hook(addBubble).intercept(chain -> {
                    View iconView = null;
                    boolean wasAttachedVisible = false;
                    boolean stackExpanded = false;
                    boolean hasParent = false;
                    int visBefore = -1;
                    float txBefore = 0f, tyBefore = 0f;
                    String bubblePkg = null;
                    String bubbleKey = null;
                    // proceed 前快照容器现存图标（proceed 可能移除旧图标）
                    java.util.List<View> existingIcons = new java.util.ArrayList<>();
                    java.util.Map<View, float[]> existingPos = new java.util.IdentityHashMap<>();
                    try {
                        Object bubble = chain.getArg(0);
                        Object pkgVal = bubble != null ? getField(bubble, "mPackageName") : null;
                        if (pkgVal instanceof String) bubblePkg = (String) pkgVal;
                        Object keyVal = bubble != null ? getField(bubble, "mKey") : null;
                        if (keyVal instanceof String) bubbleKey = (String) keyVal;
                        Object icon = bubble != null ? getField(bubble, "mIconView") : null;
                        if (icon instanceof View) {
                            iconView = (View) icon;
                            hasParent = iconView.getParent() != null;
                            visBefore = iconView.getVisibility();
                            txBefore = iconView.getTranslationX();
                            tyBefore = iconView.getTranslationY();
                            wasAttachedVisible = hasParent && visBefore == View.VISIBLE;
                        }
                        Object expanded = getField(chain.getThisObject(), "mIsExpanded");
                        stackExpanded = Boolean.TRUE.equals(expanded);
                        if (iconView != null && (bubblePkg != null || bubbleKey != null)) {
                            iconOwner.put(iconView,
                                    (bubblePkg != null ? bubblePkg : "") + "|"
                                            + (bubbleKey != null ? bubbleKey : ""));
                        }
                        Object cont = getField(chain.getThisObject(), "mBubbleContainer");
                        if (cont instanceof ViewGroup) {
                            ViewGroup vg = (ViewGroup) cont;
                            for (int i = 0; i < vg.getChildCount(); i++) {
                                View child = vg.getChildAt(i);
                                if (child == null || child == iconView) continue;
                                // 只认登记过的应用图标（overflow 图标不走
                                // addBubble、不会被登记，天然排除）
                                if (!iconOwner.containsKey(child)) continue;
                                existingIcons.add(child);
                                existingPos.put(child, new float[]{
                                        child.getTranslationX(), child.getTranslationY(),
                                        child.getScaleX(), child.getScaleY(),
                                        child.getAlpha()});
                            }
                        }
                        xlog("icon-blink2: addBubble attachedVisible=" + wasAttachedVisible
                                + " stackExpanded=" + stackExpanded
                                + (iconView != null
                                        ? " tx=" + txBefore + " ty=" + tyBefore
                                        : " icon=null"));
                        // 第四轮：1.62 真机展开态确有第二次 addBubble，但
                        // attachedVisible=false，1.61 跳过条件没满足。拆开
                        // parent 与 visibility 记录，判别到底是哪一半为假。
                        xlog("icon-blink4: addBubble parent=" + hasParent
                                + " vis=" + visBefore
                                + " stackExpanded=" + stackExpanded
                                + " tx=" + txBefore + " ty=" + tyBefore
                                + " alpha=" + (iconView != null ? iconView.getAlpha() : -1f));
                    } catch (Throwable ignored) {}
                    // 展开态 + 图标已在容器中（无论可见与否，INVISIBLE 多半是
                    // 首次 onChildAdded 置的）：跳过冗余重加——addBubble 会先把
                    // translationX 重置到堆叠位置再 remove/重加，触发飞入，
                    // 这正是行内空缺。原地恢复可见即可。
                    if (stackExpanded && iconView != null && hasParent) {
                        // 该图标重新成为当前图标，不再是被替代的旧图标
                        sReplacedOldIcons.remove(iconView);
                        try {
                            iconView.setVisibility(View.VISIBLE);
                            iconView.setAlpha(1f);
                        } catch (Throwable ignored) {}
                        xlog("icon-blink4: skip re-add in expanded state (parent present, vis was "
                                + visBefore + ")");
                        try { invoke(chain.getThisObject(), "requestUpdate"); }
                        catch (Throwable ignored) {}
                        return null;
                    }
                    Object result = chain.proceed();
                    try {
                        if (stackExpanded && iconView != null && !hasParent) {
                            // 图标此前不在容器中，必须走完 addBubble 完成加入；
                            // 但重加触发的飞入动画/INVISIBLE 要立即取消，图标
                            // 直接停在展开终点。终点优先用官方
                            // BubblePositioner.getExpandedBubbleXY(index, state)，
                            // 拿不到退回加入前保存的 translation。
                            Object stack = chain.getThisObject();
                            Object container = getField(stack, "mBubbleContainer");
                            if (container != null) {
                                try {
                                    Method cancel = findMethodSystemUi(container.getClass(),
                                            "cancelAnimationsOnView", View.class);
                                    if (cancel != null) cancel.invoke(container, iconView);
                                } catch (Throwable ignored) {}
                            }
                            try { iconView.animate().cancel(); } catch (Throwable ignored) {}
                            float tx = txBefore, ty = tyBefore;
                            String snapSource = "before";
                            try {
                                Object positioner = getField(stack, "mPositioner");
                                Object state = invoke(stack, "getState");
                                int index = container instanceof ViewGroup
                                        ? ((ViewGroup) container).indexOfChild(iconView) : -1;
                                if (positioner != null && state != null && index >= 0) {
                                    Method getXY = findMethodSystemUi(positioner.getClass(),
                                            "getExpandedBubbleXY", int.class, state.getClass());
                                    Object xy = getXY != null
                                            ? getXY.invoke(positioner, index, state) : null;
                                    if (xy instanceof android.graphics.PointF) {
                                        tx = ((android.graphics.PointF) xy).x;
                                        ty = ((android.graphics.PointF) xy).y;
                                        snapSource = "expanded-xy";
                                    }
                                }
                            } catch (Throwable ignored) {}
                            // 第五轮：snap 优先对齐现存同排图标（旧图标已在
                            // 图标行终点），同包名/key 优先，其次与槽位坐标
                            // 同排（ty 接近）且距离最近者；无现存图标才用
                            // getExpandedBubbleXY 槽位坐标。
                            View sameOwnerOld = null;
                            View alignTarget = null;
                            float bestDist = Float.MAX_VALUE;
                            for (View old : existingIcons) {
                                String owner = iconOwner.get(old);
                                boolean sameOwner = owner != null
                                        && ((bubbleKey != null && bubbleKey.length() > 0
                                                && owner.endsWith("|" + bubbleKey))
                                            || (bubblePkg != null && bubblePkg.length() > 0
                                                && owner.startsWith(bubblePkg + "|")));
                                if (sameOwner && sameOwnerOld == null) sameOwnerOld = old;
                                float[] pos = existingPos.get(old);
                                if (pos == null) continue;
                                if ("expanded-xy".equals(snapSource)
                                        && Math.abs(pos[1] - ty) > 1f) continue;
                                float dist = Math.abs(pos[0] - tx) + Math.abs(pos[1] - ty);
                                if (sameOwner) dist -= 100000f;
                                if (dist < bestDist) {
                                    bestDist = dist;
                                    alignTarget = old;
                                }
                            }
                            if (alignTarget != null) {
                                float[] pos = existingPos.get(alignTarget);
                                tx = pos[0];
                                ty = pos[1];
                                snapSource = "existing-icon";
                            }
                            // 第十轮：新图标继承对齐目标的完整呈现状态
                            // （tx/ty/scaleX/scaleY/alpha），不只位置。
                            float newScaleXBefore = iconView.getScaleX();
                            float newScaleYBefore = iconView.getScaleY();
                            float inheritScaleX = 1f, inheritScaleY = 1f, inheritAlpha = 1f;
                            if (alignTarget != null) {
                                float[] pos = existingPos.get(alignTarget);
                                if (pos != null && pos.length >= 5) {
                                    inheritScaleX = pos[2];
                                    inheritScaleY = pos[3];
                                    inheritAlpha = pos[4];
                                }
                            }
                            iconView.setTranslationX(tx);
                            iconView.setTranslationY(ty);
                            iconView.setAlpha(inheritAlpha);
                            iconView.setScaleX(inheritScaleX);
                            iconView.setScaleY(inheritScaleY);
                            iconView.setVisibility(View.VISIBLE);
                            xlog("icon-blink10: snap inherit newIcon=" + describeView(iconView)
                                    + " scaleBefore=" + newScaleXBefore + "/" + newScaleYBefore
                                    + " scaleAfter=" + inheritScaleX + "/" + inheritScaleY
                                    + " alphaAfter=" + inheritAlpha
                                    + " alignTarget=" + describeView(alignTarget));
                            xlog("icon-blink5: newIcon=" + describeView(iconView)
                                    + " pkg=" + bubblePkg + " key=" + bubbleKey
                                    + " oldIcon=" + describeView(sameOwnerOld)
                                    + " alignTarget=" + describeView(alignTarget)
                                    + " snapSource=" + snapSource
                                    + " tx=" + tx + " ty=" + ty);
                            // 同包名旧图标与新图标同帧交接：新图标已就位，
                            // 立即隐藏旧图标避免双图标/空缺；移除交给官方。
                            // 第九轮：1.67 真机录屏图标行双 W 重影——官方
                            // updateBubblePositions 把旧图标从 INVISIBLE 改回
                            // VISIBLE，与新图标同位置重叠。隐藏必须持续：
                            // 登记进 sReplacedOldIcons，updateBubblePositions
                            // 后由 rehideReplacedOldIcons 重新置 INVISIBLE。
                            // 不直接移除视图，避免破坏官方动画记账。
                            sReplacedOldIcons.remove(iconView);
                            if (sameOwnerOld != null && sameOwnerOld != iconView) {
                                try {
                                    sameOwnerOld.animate().cancel();
                                    sameOwnerOld.setVisibility(View.INVISIBLE);
                                    sReplacedOldIcons.add(sameOwnerOld);
                                    xlog("icon-blink5: hid same-owner old icon "
                                            + describeView(sameOwnerOld));
                                    xlog("icon-blink9: registered replaced old icon "
                                            + describeView(sameOwnerOld)
                                            + " replacedBy=" + describeView(iconView));
                                } catch (Throwable ignored) {}
                            }
                            xlog("icon-blink4: snapped icon to expanded XY after re-add tx="
                                    + tx + " ty=" + ty + " vis was " + visBefore);
                            try { invoke(stack, "requestUpdate"); }
                            catch (Throwable ignored) {}
                        } else if (wasAttachedVisible && iconView != null
                                && iconView.getVisibility() != View.VISIBLE) {
                            iconView.setVisibility(View.VISIBLE);
                            xlog("icon-blink: restored icon visibility after re-add in addBubble");
                        }
                    } catch (Throwable ignored) {}
                    return result;
                });
                Log.i(TAG, "Hooked BubbleStackView.addBubble (icon blink) OK");
            } else {
                Log.w(TAG, "BubbleStackView.addBubble(Bubble) not found");
            }
        } catch (Throwable t) { Log.w(TAG, "Hook icon blink: " + t.getMessage()); }

        // 10. 图标闪没第三轮。1.61 真机日志只有一条 addBubble
        //     attachedVisible=false stackExpanded=false，无 skip：冗余重加在
        //     展开态根本没发生，闪没在展开动画本身。DEX 核对：
        //     ExpandedAnimationController.expandFromStack ->
        //     startOrUpdatePathAnimation 用 175ms ObjectAnimator 沿 Path 把图标
        //     从当前 translation 动画到 getExpandedBubbleXY；onChildAdded 在
        //     mAnimatingExpand 时也会再调 startOrUpdatePathAnimation 重启动画；
        //     updateBubblePositions 在非动画期直接 setVisibility+setTranslation
        //     到展开 XY。WPS 冷启动慢只是让 TaskView 可见/内容揭示时机晚，
        //     图标行是 SystemUI 视图，WPS 藏不了它——触发条件在应用侧，
        //     机制在 SystemUI 展开动画。
        //     修复候选：同一次展开内路径动画只允许启动一次，后续重启动画
        //     （onChildAdded 等）跳过，避免已飞入/就位图标被重新拽走造成行内
        //     空缺；同时全链路打 icon-blink3 判别日志（expandFromStack /
        //     startOrUpdatePathAnimation / updateBubblePositions /
        //     addViewInternal / removeViewNoAnimation 前后图标 tx/ty/alpha/
        //     visibility），若仍闪可直接看出哪一步动了图标。
        try {
            Class<?> eacCls = cl.loadClass(
                    "com.android.wm.shell.bubbles.animation.ExpandedAnimationController");
            Class<?> palCls = cl.loadClass(
                    "com.android.wm.shell.bubbles.animation.PhysicsAnimationLayout");
            final java.util.Map<Object, Boolean> pathStarted =
                    java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
            Method expandFromStack = findMethodSystemUi(eacCls, "expandFromStack", Runnable.class);
            if (expandFromStack != null) {
                hook(expandFromStack).intercept(chain -> {
                    pathStarted.put(chain.getThisObject(), Boolean.FALSE);
                    xlog("icon-blink3: expandFromStack before " + iconStatesOf(chain.getThisObject()));
                    Object r = chain.proceed();
                    xlog("icon-blink3: expandFromStack after " + iconStatesOf(chain.getThisObject()));
                    return r;
                });
            }
            Method startPath = findMethodSystemUi(eacCls, "startOrUpdatePathAnimation", boolean.class);
            if (startPath != null) {
                hook(startPath).intercept(chain -> {
                    Object self = chain.getThisObject();
                    boolean expanding = Boolean.TRUE.equals(chain.getArg(0));
                    boolean animExpand = Boolean.TRUE.equals(getField(self, "mAnimatingExpand"));
                    xlog("icon-blink3: startOrUpdatePathAnimation expanding=" + expanding
                            + " animExpand=" + animExpand
                            + " pathStarted=" + pathStarted.get(self)
                            + " " + iconStatesOf(self));
                    if (expanding && animExpand && Boolean.TRUE.equals(pathStarted.get(self))) {
                        xlog("icon-blink3: skip path animation restart during expand");
                        return null;
                    }
                    if (expanding) pathStarted.put(self, Boolean.TRUE);
                    Object r = chain.proceed();
                    xlog("icon-blink3: startOrUpdatePathAnimation after " + iconStatesOf(self));
                    return r;
                });
            }
            Method updatePos = findMethodSystemUi(eacCls, "updateBubblePositions");
            if (updatePos != null) {
                hook(updatePos).intercept(chain -> {
                    // 第十轮：被替代旧图标还在容器里时，官方按含旧图标的
                    // childCount 算行槽位并 spring 整行（见 settle 方法注释），
                    // 拦截并按排除旧图标的计数直接落终态。
                    if (settleReplacedIconRow(chain.getThisObject())) {
                        return null;
                    }
                    String before = iconStatesOf(chain.getThisObject());
                    Object r = chain.proceed();
                    // 第九轮：官方在此把被替代旧图标改回 VISIBLE 造成双图标
                    // 重影，proceed 后持续重藏（当前展开图标永不隐藏）。
                    rehideReplacedOldIcons(chain.getThisObject(),
                            "updateBubblePositions");
                    String after = iconStatesOf(chain.getThisObject());
                    if (!before.equals(after)) {
                        xlog("icon-blink3: updateBubblePositions " + before + " -> " + after);
                    }
                    return r;
                });
            }
            Method addInternal = findMethodSystemUi(palCls, "addViewInternal",
                    View.class, int.class, ViewGroup.LayoutParams.class, boolean.class);
            if (addInternal != null) {
                hook(addInternal).intercept(chain -> {
                    Object child = chain.getArg(0);
                    xlog("icon-blink3: addViewInternal child=" + describeView(child));
                    Object r = chain.proceed();
                    xlog("icon-blink3: addViewInternal after child=" + describeView(child));
                    return r;
                });
            }
            Method removeNoAnim = findMethodSystemUi(palCls, "removeViewNoAnimation", View.class);
            if (removeNoAnim != null) {
                hook(removeNoAnim).intercept(chain -> {
                    xlog("icon-blink3: removeViewNoAnimation child=" + describeView(chain.getArg(0)));
                    return chain.proceed();
                });
            }
            Log.i(TAG, "Hooked ExpandedAnimationController (icon blink3) OK");
        } catch (Throwable t) { Log.w(TAG, "Hook icon blink3: " + t.getMessage()); }

        // 11. 小窗本体闪白/方形背景先出，第七轮统一揭示门控（冷热都覆盖）。
        //     场景分清（yong 纠正）：冷启动气泡重建、图标闪没（1.64 对齐压住）；
        //     热启动任务已存在，展开时方形白背景先出、内容晚一拍。1.65 只在
        //     任务未创建（mTaskId<=0）时藏背景，热启动不触发，修不了热启动。
        //     DEX 实证（SystemUI classes3，声明方法表）：
        //     - 白方块是 BubbleExpandedView.mExpandedViewContainer 背景色，
        //       applyThemeAttrs setBackgroundColor(mBackgroundColorFloating)，
        //       setContentVisibility 只调 TaskView/pointer alpha 不碰背景。
        //     - bubbles 包没有首帧回调：onTaskViewVisible 只有字符串、无方法；
        //       最贴近内容就绪的信号是 BubbleTaskViewListener
        //       .onTaskVisibilityChanged(taskId,true) 与回调
        //       BubbleExpandedView$6.onContentVisibilityChanged(true)。
        //       onTaskCreated 只证明任务建好、不证明首帧到，只记日志不恢复。
        //     - BubbleStackView.setExpanded(boolean,boolean) 是声明方法，
        //       是每次展开/收起的武装/复位点；updateExpandedBubble 是
        //       热启动换展开视图的路径，一并武装。
        //     门控：每次展开（setExpanded(true)/updateExpandedBubble/
        //     initialize/setContentVisibility(true) 且本次展开尚未揭示）
        //     先藏背景（透明），内容就绪信号到达才恢复；收起复位；
        //     1.5s 超时兜底，日志区分 timeout 与真实信号及耗时。
        //     只动背景色，不动 alpha/可见性。overflow 视图无任务，不处理。
        //     第八轮真机定性（1.66 热启动）：方形白背景没了，但就绪信号
        //     onTaskVisibilityChanged/onContentVisibilityChanged 热启动不
        //     再触发（任务早已可见），门控等满 1.5s 超时才恢复，期间内容
        //     半透明透出启动器；且 updateExpandedBubble 旧代码把全部已登记
        //     expandedView 都武装了。第八轮：热启动（cold=false）改用帧
        //     回调（postOnAnimation 两帧）恢复背景，冷启动仍等就绪信号；
        //     各武装点只作用于当前展开视图（provider.getExpandedView() /
        //     stack.mExpandedBubble，DEX 实证字段与方法均存在）。
        try {
            Class<?> bevCls6 = cl.loadClass("com.android.wm.shell.bubbles.BubbleExpandedView");
            Class<?> mgrCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleExpandedViewManager");
            Class<?> stackCls6 = cl.loadClass("com.android.wm.shell.bubbles.BubbleStackView");
            Class<?> posCls = cl.loadClass("com.android.wm.shell.bubbles.BubblePositioner");
            Class<?> btvCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleTaskView");
            Method initialize = findMethodSystemUi(bevCls6, "initialize",
                    mgrCls, stackCls6, posCls, boolean.class, btvCls);
            if (initialize != null) {
                hook(initialize).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object ev = chain.getThisObject();
                        int taskId = expandedTaskId(ev);
                        xlog("icon-blink6: initialize expandedView=" + describeView(ev)
                                + " taskId=" + taskId
                                + " overflow=" + getField(ev, "mIsOverflow"));
                        if (ev instanceof View) {
                            registerExpandedView((View) ev);
                            // 只武装当前展开视图：initialize 时若它不是
                            // stack 当前展开的那个，只登记不武装，展开时
                            // 由 setExpanded/updateExpandedBubble 武装。
                            Object stack = chain.getArgs() != null
                                    && chain.getArgs().size() > 1
                                    ? chain.getArg(1) : null;
                            if (currentExpandedView(stack) == ev) {
                                armRevealGate((View) ev, "initialize");
                                xlog("icon-blink8: initialize armedCount=1 taskId="
                                        + taskId);
                            } else {
                                xlog("icon-blink8: initialize skip arm, not current"
                                        + " expanded view armedCount=0 taskId=" + taskId);
                            }
                        }
                    } catch (Throwable ignored) {}
                    return r;
                });
            }
            // 每次展开重新武装、收起复位。武装在 proceed 前，背景先藏好
            // 再让官方展开动画呈现，避免白方块抢先一帧。
            Method setExpanded2 = findMethodSystemUi(stackCls6, "setExpanded",
                    boolean.class, boolean.class);
            if (setExpanded2 != null) {
                hook(setExpanded2).intercept(chain -> {
                    boolean expanded = Boolean.TRUE.equals(chain.getArg(0));
                    // 只作用于当前展开视图（stack.mExpandedBubble 对应者），
                    // 不再批量武装全部已登记视图。收起时 proceed 前先抓住
                    // 当前视图，proceed 后 mExpandedBubble 可能已被清。
                    View current = null;
                    try {
                        current = currentExpandedView(chain.getThisObject());
                        xlog("icon-blink7: setExpanded expanded=" + expanded
                                + " arg1=" + chain.getArg(1));
                        if (expanded) {
                            if (current != null) {
                                registerExpandedView(current);
                                markExpandStart(current);
                                armRevealGate(current, "setExpanded");
                                xlog("icon-blink8: setExpanded armedCount=1 taskId="
                                        + expandedTaskId(current));
                            } else {
                                xlog("icon-blink8: setExpanded skip arm, no current"
                                        + " expanded view armedCount=0");
                            }
                        }
                    } catch (Throwable ignored) {}
                    Object r = chain.proceed();
                    try {
                        if (!expanded && current != null) {
                            resetRevealGate(current, "collapse-reset");
                        }
                    } catch (Throwable ignored) {}
                    return r;
                });
            } else {
                Log.w(TAG, "BubbleStackView.setExpanded(boolean,boolean) not found");
            }
            // 热启动换展开视图路径：参数含合成 lambda 类，按名找声明方法。
            // 第九轮 DEX 实证（classes3 BubbleStackView.updateExpandedBubble）：
            // 参数 provider 是切换前的旧气泡（previouslySelected），当前展开
            // 气泡在 stack.mExpandedBubble、getExpandedView() 返回新窗。
            // 旧代码把门控武装到了旧窗（1.67 日志 task958 武装、1.5s 超时
            // 恢复在已移除的旧窗上），新窗靠 setContentVisibility 才武装。
            // 改为武装当前新窗，且仅在真实切换（旧 provider 非空、新旧窗
            // 不同）时武装，避免重排版调用把已揭示窗口背景重新藏掉。
            for (Method m : stackCls6.getDeclaredMethods()) {
                if (!"updateExpandedBubble".equals(m.getName())) continue;
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    try {
                        Object stack = chain.getThisObject();
                        Object prevProvider = chain.getArg(0);
                        xlog("icon-blink7: updateExpandedBubble provider=" + prevProvider);
                        View prevEv = expandedViewOfProvider(prevProvider);
                        View curEv = currentExpandedView(stack);
                        if (prevProvider != null && curEv != null && curEv != prevEv) {
                            registerExpandedView(curEv);
                            markExpandStart(curEv);
                            armRevealGate(curEv, "updateExpandedBubble");
                            xlog("icon-blink8: updateExpandedBubble armedCount=1 taskId="
                                    + expandedTaskId(curEv));
                            // 同 owner 替换（气泡重建）登记无闪切换，
                            // animateSwitchBubbles 时强制官方 jumpcut。
                            notePendingSeamlessSwap(stack, prevProvider, prevEv, curEv);
                        } else {
                            xlog("icon-blink8: updateExpandedBubble skip arm,"
                                    + " provider=" + prevProvider
                                    + " curEv=" + describeView(curEv)
                                    + " armedCount=0");
                        }
                    } catch (Throwable ignored) {}
                    return chain.proceed();
                });
            }
            // 第九轮无闪切换：同应用气泡重建时官方走 bubble-switch 交叉
            // 淡化（DEX 实证 animateSwitchBubbles：mExpandedViewAlphaAnimator
            // 0->1/150ms 改新窗 setContentAlpha+setBackgroundAlpha，
            // mAnimatingOutSurfaceAlphaAnimator 1->0 淡出旧窗截图并弹簧滑出），
            // 旧窗在新窗淡入未完成时被移除，yong 感知“新的覆盖旧的闪一下”。
            // 官方 jumpcut 分支同调用栈 end() 两个 animator、无滑出弹簧，
            // 是现成的无闪切换。animateSwitchBubbles 由官方在新窗内容可见
            // 后才调用（mPendingSwitchContentWait 等 mIsContentVisible，
            // 400ms 超时兜底），此时把同 owner 替换的 jumpcut 参数改 true，
            // 新窗同帧完整覆盖旧窗，不会透出未就绪表面。普通展开、切到
            // 不同应用、冷启动首次展开不登记、不改参数，保持官方动画。
            Method animateSwitch = findMethodSystemUi(stackCls6, "animateSwitchBubbles",
                    Runnable.class, boolean.class);
            if (animateSwitch != null) {
                hook(animateSwitch).intercept(chain -> {
                    boolean jumpcut = Boolean.TRUE.equals(chain.getArg(1));
                    PendingSwap pending = takePendingSeamlessSwap(chain.getThisObject());
                    if (pending == null || jumpcut) {
                        return chain.proceed();
                    }
                    View curEv = currentExpandedView(chain.getThisObject());
                    String skip = seamlessSwapSkipReason(pending, curEv);
                    if (skip != null) {
                        xlog("icon-blink9: seamless swap skip reason=" + skip
                                + " pkg=" + pending.pkg
                                + " oldEv=" + describeView(pending.oldEv)
                                + " newEv=" + describeView(curEv));
                        return chain.proceed();
                    }
                    float alphaBefore = curEv.getAlpha();
                    Object r = chain.proceed(new Object[]{chain.getArg(0), Boolean.TRUE});
                    try {
                        // 内容已可见才强制 jumpcut，背景可同帧恢复不透明，
                        // 不留门控透明期透出启动器。
                        if (isRevealGateArmed(curEv)) {
                            restoreExpandedBg(curEv, "seamless-swap");
                        }
                        Object cont = getField(chain.getThisObject(),
                                "mExpandedViewContainer");
                        xlog("icon-blink9: seamless swap applied pkg=" + pending.pkg
                                + " prevKey=" + pending.prevKey
                                + " newKey=" + pending.newKey
                                + " oldEv=" + describeView(pending.oldEv)
                                + " newEv=" + describeView(curEv)
                                + " taskId=" + expandedTaskId(curEv)
                                + " alphaBefore=" + alphaBefore
                                + " alphaAfter=" + curEv.getAlpha()
                                + " container=" + describeView(cont)
                                + " animatorsEndedByJumpcut=true");
                    } catch (Throwable ignored) {}
                    return r;
                });
            } else {
                Log.w(TAG, "BubbleStackView.animateSwitchBubbles not found");
            }
            // 第十一轮：指向图标的三角（pointer）挪一下。DEX 实证
            // BubbleStackView.updatePointerPosition(animate) 按
            // getBubbleIndex(展开气泡) + getState()（numberOfBubbles=
            // 容器 childCount）算图标槽位 x，再调
            // BubbleExpandedView.setPointerPosition(x, onLeft, animate)；
            // animate=true 时 post 的 lambda 用 ViewPropertyAnimator
            // 把 mPointerView 滑到 mPointerPos，false 时直接落位。
            // 同 owner 替换期间 childCount 含被替代旧图标（暂时多 1），
            // 目标槽位被带偏（1.69 实测终态 tx=489.5，临时三槽位
            // 目标偏左约 118px）；updateExpandedBubble 先以
            // animate=false 把三角直接放到偏左位置，旧图标移除后
            // 后续 animate=true 调用再把它滑回图标正下方，yong 看到
            // 的就是三角挪一下。1.69 settle 只处理了图标行、没处理
            // pointer。修法见 settlePointerPosition：替换期间按排除
            // 旧图标的计数算目标并强制不动画，普通展开跟随、切不同
            // 应用滑动、收起不含被替代旧图标，不受影响。
            Method updatePointer = findMethodSystemUi(stackCls6,
                    "updatePointerPosition", boolean.class);
            if (updatePointer != null) {
                hook(updatePointer).intercept(chain -> {
                    boolean animate = Boolean.TRUE.equals(chain.getArg(0));
                    if (settlePointerPosition(chain.getThisObject(), animate)) {
                        return null;
                    }
                    return chain.proceed();
                });
            } else {
                Log.w(TAG, "BubbleStackView.updatePointerPosition not found");
            }
            Method setContentVis = findMethodSystemUi(bevCls6, "setContentVisibility", boolean.class);
            if (setContentVis != null) {
                hook(setContentVis).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object ev = chain.getThisObject();
                        boolean visible = Boolean.TRUE.equals(chain.getArg(0));
                        int taskId = expandedTaskId(ev);
                        xlog("icon-blink6: setContentVisibility visible=" + visible
                                + " taskId=" + taskId
                                + " expandedView=" + describeView(ev));
                        // 冷热都进门控：本次展开尚未揭示才武装；已揭示后
                        // 再来的 setContentVisibility(true) 不重复藏背景。
                        if (visible && ev instanceof View) {
                            registerExpandedView((View) ev);
                            // ev 本身即当前展开视图，武装范围恒为 1。
                            armRevealGateIfNotRevealed((View) ev, "setContentVisibility");
                            xlog("icon-blink8: setContentVisibility armedCount=1 taskId="
                                    + taskId);
                        }
                    } catch (Throwable ignored) {}
                    return r;
                });
            }
            Method applyTheme = findMethodSystemUi(bevCls6, "applyThemeAttrs");
            if (applyTheme != null) {
                hook(applyTheme).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        // 主题刷新会把背景色设回去；门控武装期重新透明。
                        Object ev = chain.getThisObject();
                        if (ev instanceof View && isRevealGateArmed((View) ev)) {
                            Object cont = getField(ev, "mExpandedViewContainer");
                            if (cont instanceof View) ((View) cont).setBackgroundColor(0);
                            xlog("icon-blink6: applyThemeAttrs re-hid bg expandedView="
                                    + describeView(ev));
                        }
                    } catch (Throwable ignored) {}
                    return r;
                });
            }
            Class<?> listenerCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleTaskViewListener");
            Method onTaskCreated = findMethodSystemUi(listenerCls, "onTaskCreated",
                    int.class, android.content.ComponentName.class);
            if (onTaskCreated != null) {
                hook(onTaskCreated).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object ev = expandedViewOfListener(chain.getThisObject());
                        xlog("icon-blink6: onTaskCreated taskId=" + chain.getArg(0)
                                + " expandedView=" + describeView(ev));
                        // 任务建好不等于首帧到：只记时序，不恢复背景，
                        // 等 onTaskVisibilityChanged/onContentVisibilityChanged。
                        if (ev instanceof View) {
                            xlog("icon-blink7: onTaskCreated (log only) taskId="
                                    + chain.getArg(0) + " gateArmed="
                                    + isRevealGateArmed((View) ev));
                        }
                    } catch (Throwable ignored) {}
                    return r;
                });
            }
            Method onTaskVis = findMethodSystemUi(listenerCls, "onTaskVisibilityChanged",
                    int.class, boolean.class);
            if (onTaskVis != null) {
                hook(onTaskVis).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        boolean visible = Boolean.TRUE.equals(chain.getArg(1));
                        Object ev = expandedViewOfListener(chain.getThisObject());
                        xlog("icon-blink6: onTaskVisibilityChanged visible=" + visible
                                + " taskId=" + chain.getArg(0)
                                + " expandedView=" + describeView(ev));
                        if (ev instanceof View) {
                            if (visible) {
                                restoreExpandedBg((View) ev, "onTaskVisibilityChanged");
                            } else {
                                resetRevealGate((View) ev, "task-hidden-reset");
                            }
                        }
                    } catch (Throwable ignored) {}
                    return r;
                });
            }
            // 回调侧就绪信号：BubbleExpandedView$6.onContentVisibilityChanged。
            try {
                Class<?> callbackCls = cl.loadClass(
                        "com.android.wm.shell.bubbles.BubbleExpandedView$6");
                Method onContentVis = findMethodSystemUi(callbackCls,
                        "onContentVisibilityChanged", boolean.class);
                if (onContentVis != null) {
                    hook(onContentVis).intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            boolean visible = Boolean.TRUE.equals(chain.getArg(0));
                            Object ev = getField(chain.getThisObject(), "this$0");
                            xlog("icon-blink7: onContentVisibilityChanged visible="
                                    + visible + " expandedView=" + describeView(ev));
                            if (visible && ev instanceof View) {
                                restoreExpandedBg((View) ev, "onContentVisibilityChanged");
                            }
                        } catch (Throwable ignored) {}
                        return r;
                    });
                }
            } catch (Throwable t) {
                Log.w(TAG, "Hook onContentVisibilityChanged: " + t.getMessage());
            }
            Log.i(TAG, "Hooked BubbleExpandedView reveal gate (icon blink7) OK");
        } catch (Throwable t) { Log.w(TAG, "Hook icon blink7: " + t.getMessage()); }

        // 外部调用入口：BubblesManager 一创建就把广播接收器挂上去。
        // 只有拿到 manager 实例才能调用 BubbleController.expandStackAndSelectAppBubble；
        // 注意 hook 构造函数时 proceed() 返回 null，新实例要从 chain.getThisObject() 取。
        try {
            Class<?> bubblesCls = cl.loadClass("com.android.systemui.wmshell.BubblesManager");
            for (java.lang.reflect.Constructor<?> ctor : bubblesCls.getDeclaredConstructors()) {
                hook(ctor).intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        java.util.List<Object> args = chain.getArgs();
                        Object arg0 = args != null && args.size() > 0 ? args.get(0) : null;
                        Context appCtx = arg0 instanceof Context ? (Context) arg0 : null;
                        if (appCtx != null) sSystemUiContext = appCtx;
                        BubbleBroadcastBridge.attach(appCtx, self);
                    } catch (Throwable t) { Log.w(TAG, "attach bridge: " + t.getMessage()); }
                    return result;
                });
            }
            Log.i(TAG, "Hooked BubblesManager ctor for gesture bridge");
        } catch (Throwable t) { Log.w(TAG, "Hook BubblesManager ctor: " + t.getMessage()); }

        installLandscapeBubbleHooks(cl);

        Log.i(TAG, "All SystemUI hooks installed");
    }

    /**
     * 手势触发的入口：没有 NotificationEntry，直接按包名/组件建一个应用气泡。
     *
     * <p>复用 {@link #expandAppBubbleA17} 里已经验证过的官方配方
     * （Bubble + expandStackAndSelectAppBubble），并沿用模块对
     * 「刚强制创建的气泡别被 Ranking/Channel 立刻移除」的保护。
     */
    static boolean showAppBubbleFromGesture(Object bubblesManager, Context ctx,
            String pkg, String activityName, int userId) {
        try {
            Object bubblesImpl = getFieldSystemUi(bubblesManager, "mBubbles");
            Object controller = bubblesImpl != null ? getFieldSystemUi(bubblesImpl, "this$0") : null;
            if (controller == null) {
                Log.w(TAG, "gesture bubble: BubbleController not found");
                return false;
            }
            Intent launchIntent = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            Intent intent = new Intent(launchIntent != null ? launchIntent : new Intent());
            intent.setPackage(pkg);
            if (activityName != null && !activityName.isEmpty()) {
                String cls = activityName.startsWith(".") ? pkg + activityName : activityName;
                intent.setComponent(new ComponentName(pkg, cls));
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);

            UserHandle user = (UserHandle) UserHandle.class.getMethod("of", int.class)
                    .invoke(null, userId);

            // 记下这个 key，让 dismissBubbleWithKey 的保护窗口生效
            try {
                Class<?> bubbleCls = controller.getClass().getClassLoader()
                        .loadClass("com.android.wm.shell.bubbles.Bubble");
                Method keyForApp = findMethodSystemUi(bubbleCls, "getAppBubbleKeyForApp",
                        String.class, UserHandle.class);
                if (keyForApp != null) {
                    String key = (String) keyForApp.invoke(null, pkg, user);
                    rememberForcedBubble(key);
                }
            } catch (Throwable ignored) {}

            Runnable work = () -> {
                boolean done = expandAppBubbleA17(controller, intent, user, "gesture");
                if (!done) done = expandAppBubbleLegacy(controller, intent, user, "gesture");
                Log.i(TAG, "gesture bubble " + pkg + ": " + (done ? "expanded" : "failed"));
            };
            Object executor = getFieldSystemUi(controller, "mMainExecutor");
            Method execute = executor != null
                    ? findMethodSystemUi(executor.getClass(), "execute", Runnable.class) : null;
            if (execute != null) execute.invoke(executor, work); else work.run();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "gesture bubble failed: " + t.getMessage());
            return false;
        }
    }


    private static boolean expandAppBubbleFromNotification(Object bubblesManager, Object entry, String reason) {
        try {
            Object sbn = getFieldSystemUi(entry, "mSbn");
            if (sbn == null) return false;
            String pkg = (String) sbn.getClass().getMethod("getPackageName").invoke(sbn);
            int userId = 0;
            try { userId = (int) sbn.getClass().getMethod("getUserId").invoke(sbn); } catch (Throwable ignored) {}
            if (userId < 0) userId = 0;
            UserHandle user = (UserHandle) UserHandle.class.getMethod("of", int.class).invoke(null, userId);
            Object bubblesImpl = getFieldSystemUi(bubblesManager, "mBubbles");
            Object controller = getFieldSystemUi(bubblesImpl, "this$0");
            if (controller == null || pkg == null) return false;
            Notification notif = (Notification) invokeSystemUi(sbn, "getNotification");
            Context ctx = (Context) getFieldSystemUi(controller, "mContext");
            Intent targetIntent = getNotificationTargetIntent(notif, pkg);
            Intent launchIntent = ctx != null ? ctx.getPackageManager().getLaunchIntentForPackage(pkg) : null;
            if (targetIntent == null) targetIntent = launchIntent;
            if (targetIntent == null || launchIntent == null) {
                Log.w(TAG, reason + ": skip app bubble, no target intent for " + pkg);
                collapseShadeFromManager(bubblesManager);
                return true;
            }
            if (targetIntent.getPackage() == null) {
                targetIntent.setPackage(pkg);
            }
            targetIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            final Intent finalIntent = targetIntent;
            final UserHandle finalUser = user;
            Runnable work = () -> {
                try {
                    boolean done = expandAppBubbleA17(controller, finalIntent, finalUser, reason);
                    if (!done) done = expandAppBubbleLegacy(controller, finalIntent, finalUser, reason);
                    if (done) {
                        Log.i(TAG, reason + ": expanded app bubble for " + pkg);
                        runOnSysuiMain(bubblesManager, () -> dismissClickedNotificationIfAutoCancel(bubblesManager, entry));
                        runOnSysuiMain(bubblesManager, () -> collapseShadeFromManager(bubblesManager));
                    } else {
                        Log.w(TAG, reason + ": app bubble expand method not found");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, reason + ": app bubble expand failed: " + t.getMessage());
                }
            };
            Object executor = getFieldSystemUi(controller, "mMainExecutor");
            Method execute = executor != null ? findMethodSystemUi(executor.getClass(), "execute", Runnable.class) : null;
            if (execute != null) execute.invoke(executor, work); else work.run();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, reason + ": app bubble schedule failed: " + t.getMessage());
            return false;
        }
    }

    /**
     * Android 17 官方配方（与 BubbleController$IBubblesImpl$$ExternalSyntheticLambda13 / IBubbles.showAppBubble 一致）：
     *   key    = Bubble.getAppBubbleKeyForApp(intent.getPackage(), user)
     *   bubble = data.findAndRemoveBubbleFromOverflow(key)
     *   if (bubble == null) {
     *       pm   = BubbleController.getPackageManagerForUser(user.getIdentifier(), data.mContext)
     *       icon = data.mAppInfoProvider.getActivityInfoIcon(pm, intent)
     *       bubble = new Bubble(intent, user, icon, Bubble$BubbleType.TYPE_APP, key)
     *   }
     *   controller.expandStackAndSelectAppBubble(bubble, EntryPoint.NOTIFICATION_BUBBLE_BUTTON, null)
     *
     * Android 17 已删除旧的
     * expandStackAndSelectBubble(Intent, UserHandle, EntryPoint, BubbleBarLocation)，这是通知横幅气泡
     * 点击后打不开小窗的根因。
     */
    private static boolean expandAppBubbleA17(Object controller, Intent intent, UserHandle user, String reason) {
        try {
            ClassLoader cl = controller.getClass().getClassLoader();
            Class<?> bubbleCls = cl.loadClass("com.android.wm.shell.bubbles.Bubble");
            Class<?> dataCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleData");
            Class<?> typeCls = cl.loadClass("com.android.wm.shell.bubbles.Bubble$BubbleType");
            Class<?> epCls = cl.loadClass("com.android.wm.shell.shared.bubbles.logging.EntryPoint");
            Class<?> reqCls = cl.loadClass("com.android.wm.shell.shared.bubbles.BubbleBarLocation$UpdateLocationRequest");

            Method expand = findMethodSystemUi(controller.getClass(), "expandStackAndSelectAppBubble",
                    bubbleCls, epCls, reqCls);
            if (expand == null) return false;

            Object data = getFieldSystemUi(controller, "mBubbleData");
            if (data == null) return false;

            String pkg = intent.getPackage();
            if (pkg == null) return false;

            Method keyForApp = findMethodSystemUi(bubbleCls, "getAppBubbleKeyForApp", String.class, UserHandle.class);
            if (keyForApp == null) return false;
            String key = (String) keyForApp.invoke(null, pkg, user);

            Method findOverflow = findMethodSystemUi(dataCls, "findAndRemoveBubbleFromOverflow", String.class);
            Object bubble = findOverflow != null ? findOverflow.invoke(data, key) : null;

            if (bubble == null) {
                Object typeApp = enumConstant(typeCls, "TYPE_APP");
                if (typeApp == null) return false;
                Context dataCtx = (Context) getFieldSystemUi(data, "mContext");
                if (dataCtx == null) return false;
                Object pm;
                Method getPm = findMethodSystemUi(controller.getClass(),
                        "getPackageManagerForUser", int.class, Context.class);
                pm = getPm != null ? getPm.invoke(null, userIdOf(user), dataCtx)
                        : dataCtx.getPackageManager();
                Object icon = null;
                Object appInfoProvider = getFieldSystemUi(data, "mAppInfoProvider");
                if (appInfoProvider != null) {
                    Method getIcon = findMethodSystemUi(appInfoProvider.getClass(), "getActivityInfoIcon",
                            android.content.pm.PackageManager.class, Intent.class);
                    if (getIcon != null) {
                        try { icon = getIcon.invoke(appInfoProvider, pm, intent); } catch (Throwable ignored) {}
                    }
                }
                java.lang.reflect.Constructor<?> ctor = bubbleCls.getConstructor(
                        Intent.class, UserHandle.class, android.graphics.drawable.Icon.class, typeCls, String.class);
                bubble = ctor.newInstance(intent, user, icon, typeApp, key);
            }
            if (bubble == null) return false;

            Object entryPoint = enumConstant(epCls, "NOTIFICATION_BUBBLE_BUTTON");
            if (entryPoint == null) entryPoint = findEntryPoint(cl, "NOTIFICATION");
            if (entryPoint == null) return false;

            expand.invoke(controller, bubble, entryPoint, null);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, reason + ": A17 expand failed: " + t.getMessage());
            return false;
        }
    }

    /** Android 16 及以前的旧 API，保留作为回退。 */
    private static boolean expandAppBubbleLegacy(Object controller, Intent intent, UserHandle user, String reason) {
        try {
            ClassLoader cl = controller.getClass().getClassLoader();
            Object entryPoint = findEntryPoint(cl, "NOTIFICATION");
            Class<?> locCls = clOrNull(cl, "com.android.wm.shell.shared.bubbles.BubbleBarLocation");
            Method expand = findMethodSystemUi(controller.getClass(), "expandStackAndSelectBubble",
                    Intent.class, UserHandle.class,
                    entryPoint != null ? entryPoint.getClass() : Object.class, locCls);
            if (expand == null) {
                for (Method m : controller.getClass().getDeclaredMethods()) {
                    if (m.getName().equals("expandStackAndSelectBubble")
                            && m.getParameterCount() == 4
                            && m.getParameterTypes()[0] == Intent.class) {
                        m.setAccessible(true);
                        expand = m;
                        break;
                    }
                }
            }
            if (expand == null) return false;
            expand.invoke(controller, intent, user, entryPoint, null);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, reason + ": legacy expand failed: " + t.getMessage());
            return false;
        }
    }

    private static Object enumConstant(Class<?> enumCls, String name) {
        try {
            for (Object o : (Object[]) enumCls.getMethod("values").invoke(null)) {
                if (name.equals(o.toString())) return o;
            }
        } catch (Throwable t) { Log.w(TAG, "enumConstant: " + t.getMessage()); }
        return null;
    }

    private static int userIdOf(UserHandle user) {
        try {
            Object id = invokeSystemUi(user, "getIdentifier");
            if (id instanceof Integer) return (Integer) id;
        } catch (Throwable ignored) {}
        try {
            Method m = UserHandle.class.getMethod("getUserId", UserHandle.class);
            return (Integer) m.invoke(null, user);
        } catch (Throwable ignored) {}
        return 0;
    }

    private static Intent getNotificationTargetIntent(Notification notif, String pkg) {
        try {
            PendingIntent pi = notif != null ? notif.contentIntent : null;
            Intent intent = null;
            if (pi != null) {
                Method getIntent = findMethodSystemUi(pi.getClass(), "getIntent");
                if (getIntent != null) intent = (Intent) getIntent.invoke(pi);
            }
            if (intent == null) return null;
            Intent copy = new Intent(intent);
            copy.putExtra("IS_FROM_NOTIFICATION", true);
            if (pkg != null && copy.getPackage() == null) {
                copy.setPackage(pkg);
            }
            return copy;
        } catch (Throwable t) {
            Log.w(TAG, "notification target intent: " + t.getMessage());
            return null;
        }
    }

    private static void dismissClickedNotificationIfAutoCancel(Object bubblesManager, Object entry) {
        try {
            Object sbn = getFieldSystemUi(entry, "mSbn");
            Notification notif = sbn != null ? (Notification) invokeSystemUi(sbn, "getNotification") : null;
            if (notif == null || (notif.flags & Notification.FLAG_AUTO_CANCEL) == 0) return;
            Object visibilityProvider = getFieldSystemUi(bubblesManager, "mVisibilityProvider");
            Object visibility = null;
            if (visibilityProvider != null) {
                Method obtain = findCompatibleMethodByName(visibilityProvider.getClass(), "obtain", entry.getClass());
                if (obtain == null) obtain = findCompatibleMethodByName(visibilityProvider.getClass(), "obtain", String.class);
                if (obtain != null) {
                    Class<?> argType = obtain.getParameterTypes()[0];
                    Object arg = argType == String.class ? getFieldSystemUi(entry, "key") : entry;
                    visibility = obtain.invoke(visibilityProvider, arg);
                }
            }
            ClassLoader cl = bubblesManager.getClass().getClassLoader();
            Class<?> statsCls = cl.loadClass("com.android.systemui.statusbar.notification.collection.notifcollection.DismissedByUserStats");
            Object stats = null;
            for (java.lang.reflect.Constructor<?> c : statsCls.getDeclaredConstructors()) {
                if (c.getParameterCount() == 2) {
                    c.setAccessible(true);
                    stats = c.newInstance(1, visibility);
                    break;
                }
            }
            if (stats == null) return;
            Object callbacks = getFieldSystemUi(bubblesManager, "mCallbacks");
            if (callbacks instanceof java.util.List) {
                for (Object cb : (java.util.List<?>) callbacks) {
                    Method remove = findMethodByNameAndCount(cb.getClass(), "removeNotification", 2);
                    if (remove != null) remove.invoke(cb, entry, stats);
                }
                Log.i(TAG, "dismissed clicked auto-cancel notification");
            }
        } catch (Throwable t) {
            Throwable cause = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            Log.w(TAG, "dismiss clicked notification: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    private static void runOnSysuiMain(Object bubblesManager, Runnable runnable) {
        try {
            Object executor = getFieldSystemUi(bubblesManager, "mSysuiMainExecutor");
            Method execute = executor != null ? findMethodSystemUi(executor.getClass(), "execute", Runnable.class) : null;
            if (execute != null) {
                execute.invoke(executor, runnable);
            } else {
                new android.os.Handler(Looper.getMainLooper()).post(runnable);
            }
        } catch (Throwable t) {
            try { runnable.run(); } catch (Throwable ignored) {}
        }
    }

    private static void collapseShadeFromManager(Object bubblesManager) {
        try {
            Object shadeController = getFieldSystemUi(bubblesManager, "mShadeController");
            if (shadeController == null) return;
            Method postForce = findMethodSystemUi(shadeController.getClass(), "postAnimateForceCollapseShade");
            if (postForce != null) { postForce.invoke(shadeController); return; }
            Method instant = findMethodSystemUi(shadeController.getClass(), "instantCollapseShade");
            if (instant != null) { instant.invoke(shadeController); return; }
            Method full = findMethodSystemUi(shadeController.getClass(), "animateCollapseShade", int.class, boolean.class, boolean.class);
            if (full != null) { full.invoke(shadeController, 2, true, true); return; }
            Method normal = findMethodSystemUi(shadeController.getClass(), "animateCollapseShade", int.class);
            if (normal != null) normal.invoke(shadeController, 0);
        } catch (Throwable t) {
            Log.w(TAG, "collapseShade: " + t.getMessage());
        }
    }

    private static Method findMethodByNameAndCount(Class<?> c, String n, int count) {
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(n) && m.getParameterCount() == count) {
                    m.setAccessible(true);
                    return m;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static Method findCompatibleMethodByName(Class<?> c, String n, Class<?> argType) {
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(n) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isAssignableFrom(argType)) {
                    m.setAccessible(true);
                    return m;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static Class<?> clOrNull(ClassLoader cl, String name) {
        try { return cl.loadClass(name); } catch (Throwable t) { return null; }
    }

    private static Object findEntryPoint(ClassLoader cl, String name) {
        try {
            Class<?> epCls = cl.loadClass("com.android.wm.shell.shared.bubbles.logging.EntryPoint");
            for (Object e : (Object[]) epCls.getDeclaredField("$VALUES").get(null)) {
                if (name.equals(e.toString())) return e;
            }
        } catch (Throwable t) { Log.w(TAG, "findEntryPoint: " + t.getMessage()); }
        return null;
    }

    private static void rememberForcedBubble(String key) {
        if (key != null) sForcedBubbleKeys.put(key, System.currentTimeMillis());
    }

    private static boolean isRecentlyForcedBubble(String key) {
        if (key == null) return false;
        Long ts = sForcedBubbleKeys.get(key);
        if (ts == null) return false;
        long age = System.currentTimeMillis() - ts;
        if (age > FORCED_BUBBLE_GRACE_MS) {
            sForcedBubbleKeys.remove(key);
            return false;
        }
        return true;
    }

    private static void injectBubbleMetadata(Object entry, Notification notif) {
        try {
            java.lang.reflect.Field metaField = findFieldSystemUi(entry.getClass(), "mBubbleMetadata");
            if (metaField == null) return;
            metaField.setAccessible(true);
            Object existing = metaField.get(entry);
            if (existing instanceof Notification.BubbleMetadata) {
                setNotificationBubbleMetadata(notif, (Notification.BubbleMetadata) existing);
                return;
            }
            Notification.BubbleMetadata.Builder builder = new Notification.BubbleMetadata.Builder();
            builder.setIntent(notif.contentIntent);
            builder.setDeleteIntent(notif.deleteIntent);
            int iconResId = 0;
            try {
                java.lang.reflect.Method getSmall = notif.getClass().getMethod("getSmallIcon");
                Object smallIcon = getSmall.invoke(notif);
                if (smallIcon != null) {
                    java.lang.reflect.Method getRes = smallIcon.getClass().getMethod("getResId");
                    iconResId = (int) getRes.invoke(smallIcon);
                }
            } catch (Throwable ignore) {}
            String pkg = null;
            try {
                java.lang.reflect.Method m = notif.getClass().getMethod("getPackageName");
                pkg = (String) m.invoke(notif);
            } catch (Throwable ignore) {}
            try {
                if (iconResId != 0) {
                    builder.getClass().getMethod("setIcon", int.class).invoke(builder, iconResId);
                } else if (pkg != null) {
                    builder.getClass().getMethod("setShortcutId", String.class).invoke(builder, pkg);
                } else {
                    return;
                }
            } catch (Throwable t) {
                Log.w(TAG, "icon/shortcut set failed: " + t.getMessage());
                return;
            }
            Notification.BubbleMetadata metadata = builder.build();
            setNotificationBubbleMetadata(notif, metadata);
            metaField.set(entry, metadata);
            Log.i(TAG, "Set bubble metadata OK for " + pkg);
        } catch (Throwable t) {
            Log.w(TAG, "injectBubbleMetadata: " + t.getMessage());
        }
    }

    private static void setNotificationBubbleMetadata(Notification notif, Notification.BubbleMetadata metadata) {
        try {
            Method m = notif.getClass().getMethod("setBubbleMetadata", Notification.BubbleMetadata.class);
            m.invoke(notif, metadata);
            return;
        } catch (Throwable ignored) {}
        try {
            java.lang.reflect.Field f = findFieldSystemUi(notif.getClass(), "mBubbleMetadata");
            if (f == null) f = findFieldSystemUi(notif.getClass(), "bubbleMetadata");
            if (f != null) {
                f.setAccessible(true);
                f.set(notif, metadata);
            }
        } catch (Throwable t) {
            Log.w(TAG, "setNotificationBubbleMetadata: " + t.getMessage());
        }
    }

    private static Object getField(Object obj, String name) {
        try { java.lang.reflect.Field f = obj.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(obj); }
        catch (Throwable t) { return null; }
    }
    private static Object invoke(Object obj, String method) {
        try { java.lang.reflect.Method m = findMethodSystemUi(obj.getClass(), method); return m != null ? m.invoke(obj) : null; }
        catch (Throwable t) { return null; }
    }
    private static java.lang.reflect.Field findField(Class<?> c, String n) {
        while (c != null) { try { return c.getDeclaredField(n); } catch (NoSuchFieldException e) { c = c.getSuperclass(); } } return null;
    }
    private static java.lang.reflect.Method findMethod(Class<?> c, String n, Class<?>... p) {
        while (c != null) { try { java.lang.reflect.Method m = c.getDeclaredMethod(n, p); m.setAccessible(true); return m; } catch (NoSuchMethodException e) { c = c.getSuperclass(); } } return null;
    }

    // ===== 气泡小窗底部按钮：把官方「管理」按钮改造成「关闭 | 展开」双区域按钮 =====

    /** 标记我们装到官方按钮上的监听，避免每轮重复叠加。 */
    private static final int CORNER_TOUCH_TAG = 0x4d4f5245; // "MORE"

    /**
     * 为什么是一颗按钮的两个区域，而不是两颗按钮：
     *
     * <p>官方 {@code mExpandedViewContainer} 是 {@code setClipChildren(false)} 之外还带
     * {@code setClipToOutline(true)} 的 FrameLayout，展开窗上滑 / 收起时容器本身在被裁，
     * 「管理」按钮在容器内会被裁掉一半、再整条消失。任何挂在容器外面的自造按钮都跟不上这条
     * 裁剪边界 —— 这就是之前右侧按钮“原地不动”的根因。
     *
     * <p>所以只保留官方这一颗 View，用 {@code MirrorDrawable} 把它的背景画成左右两半
     * （左「关闭小窗」、右「展开小窗」，中间一条分隔线），触摸按 {@code getX()} 分派。
     * 同一颗 View 必然同一行、同一动画、同一条裁剪边界，不可能再脱节。
     *
     * <p>点击走 {@code OnTouchListener} 而不是 {@code OnClickListener}：TouchListener 先于
     * 官方自己的 click 处理执行，返回 true 直接吃掉 DOWN/UP，不会被官方「管理菜单」抢走。
     */
    private static void applyCornerButtonActions(Object expandedView, View manageButton) {
        try {
            // overflow 抽屉没有可关闭/展开的任务。
            Object isOverflow = getField(expandedView, "mIsOverflow");
            Object bubble = getField(expandedView, "mBubble");
            Object bubbleKey = invoke(expandedView, "getBubbleKey");
            if (Boolean.TRUE.equals(isOverflow)
                    || "Overflow".equals(bubbleKey)
                    || bubble == null) {
                Log.i(TAG, "corner action: skip overflow drawer");
                return;
            }

            if (!(manageButton instanceof android.widget.TextView)) {
                Log.i(TAG, "corner action: manage button is not a TextView; skipped");
                return;
            }
            final android.widget.TextView tv = (android.widget.TextView) manageButton;

            // 按钮自身的文字必须清空：TextView 会先把 setText 的文字画一遍，MirrorDrawable 再
            // 画一遍，同一个位置就出现重影。这里只保留等宽占位，让按钮尺寸够放两段文字，
            // 真正的两段文案全部由 MirrorDrawable 画。
            tv.setText("\u3000\u3000\u3000\u3000\u3000\u3000\u3000\u3000\u3000\u3000");
            tv.setSingleLine(true);
            tv.setEllipsize(null);
            tv.setGravity(android.view.Gravity.CENTER);
            tv.setOnClickListener(null);
            tv.setClickable(true);

            // 背景换成「原背景镜像成左右两半」的包装；原始背景在每轮更新时重新取，
            // 主题切换后也能跟上。
            Object painted = tv.getTag(CORNER_TOUCH_TAG);
            MirrorDrawable mirror = painted instanceof MirrorDrawable ? (MirrorDrawable) painted : null;
            if (mirror == null || mirror.src != snapshotBackground(tv)) {
                mirror = new MirrorDrawable(tv.getBackground(), tv);
                tv.setTag(CORNER_TOUCH_TAG, mirror);
                tv.setBackground(mirror);
            }
            mirror.bind(tv);

            tv.setOnTouchListener((v, event) -> {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        v.animate().cancel();
                        v.setPressed(true);
                        return true;
                    case android.view.MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        boolean left = event.getX() < v.getWidth() / 2f;
                        xlog("TAP x=" + (int) event.getX() + " width=" + v.getWidth()
                                + " -> " + (left ? "dismiss" : "fullscreen"));
                        if (left) {
                            dismissBubbleAsUserGesture(expandedView);
                        } else {
                            expandBubbleFullscreen(expandedView);
                        }
                        return true;
                    default:
                        return true;
                }
            });
            Log.i(TAG, "corner action: single button split into close|expand");
        } catch (Throwable t) {
            Log.i(TAG, "corner action install failed: " + t.getMessage(), t);
        }
    }

    /** 取按钮当前背景（去掉我们自己包的那一层），用于判断是否需要重建包装。 */
    private static android.graphics.drawable.Drawable snapshotBackground(View v) {
        android.graphics.drawable.Drawable bg = v.getBackground();
        if (bg instanceof MirrorDrawable) return ((MirrorDrawable) bg).src;
        return bg;
    }

    /**
     * 把官方按钮背景镜像成左右两半，各画一段文案：
     * 左半区原样画「关闭小窗」，右半区画「展开小窗」，中间一条竖分隔线；
     * 左右两半各自用原背景的对应一半，视觉上仍是同一颗胶囊。
     */
    static class MirrorDrawable extends android.graphics.drawable.Drawable {
        final android.graphics.drawable.Drawable src;
        android.widget.TextView host;
        final android.graphics.Paint textPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.Paint dividerPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.Rect bounds = new android.graphics.Rect();

        MirrorDrawable(android.graphics.drawable.Drawable src, android.widget.TextView host) {
            this.src = src;
            this.host = host;
            dividerPaint.setStyle(android.graphics.Paint.Style.STROKE);
        }

        void bind(android.widget.TextView host) {
            this.host = host;
            textPaint.setTextSize(host.getTextSize());
            textPaint.setTextAlign(android.graphics.Paint.Align.CENTER);
            textPaint.setTypeface(host.getTypeface());
            try {
                textPaint.setColor(host.getCurrentTextColor());
            } catch (Throwable ignored) {
                textPaint.setColor(0xff1b1b1b);
            }
            dividerPaint.setColor(0x33808080);
            dividerPaint.setStrokeWidth(Math.max(1f, host.getResources().getDisplayMetrics().density));
        }

        @Override public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            if (b.isEmpty()) return;
            int mid = b.centerX();
            // 左半区
            int save = canvas.save();
            canvas.clipRect(b.left, b.top, mid, b.bottom);
            if (src != null) {
                src.setBounds(b);
                src.draw(canvas);
            }
            drawLabel(canvas, "关闭小窗", b.left, mid, b.top, b.bottom);
            canvas.restoreToCount(save);
            // 右半区
            save = canvas.save();
            canvas.clipRect(mid, b.top, b.right, b.bottom);
            if (src != null) {
                src.setBounds(b);
                src.draw(canvas);
            }
            drawLabel(canvas, "展开小窗", mid, b.right, b.top, b.bottom);
            canvas.restoreToCount(save);
            // 分隔线：顶部与底部都留白，看起来像两颗并排的胶囊而不是被一根划线劈开
            int inset = Math.round(b.height() * 0.30f);
            canvas.drawLine(mid, b.top + inset, mid, b.bottom - inset, dividerPaint);
        }

        private void drawLabel(android.graphics.Canvas canvas, String text, int left, int right, int top, int bottom) {
            android.graphics.Paint.FontMetrics fm = textPaint.getFontMetrics();
            float baseline = (top + bottom) / 2f - (fm.ascent + fm.descent) / 2f;
            // 半区窄于文字时等比缩小，避免两段文字互相压到分隔线上
            float avail = (right - left) * 0.86f;
            float w = textPaint.measureText(text);
            if (w > avail && w > 0) {
                float scale = avail / w;
                int save = canvas.save();
                canvas.scale(scale, scale, (left + right) / 2f, baseline);
                canvas.drawText(text, (left + right) / 2f, baseline, textPaint);
                canvas.restoreToCount(save);
            } else {
                canvas.drawText(text, (left + right) / 2f, baseline, textPaint);
            }
        }

        @Override public void setAlpha(int alpha) {
            if (src != null) src.setAlpha(alpha);
        }

        @Override public void setColorFilter(android.graphics.ColorFilter cf) {
            if (src != null) src.setColorFilter(cf);
        }

        @Override public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }

        @Override protected void onBoundsChange(android.graphics.Rect r) {
            super.onBoundsChange(r);
            bounds.set(r);
        }

        @Override public boolean isStateful() { return true; }

        @Override protected boolean onStateChange(int[] state) {
            if (src != null) src.setState(state);
            return true;
        }

        @Override public int getIntrinsicWidth() { return src != null ? src.getIntrinsicWidth() : -1; }

        @Override public int getIntrinsicHeight() { return src != null ? src.getIntrinsicHeight() : -1; }
    }

        /**
     * 把官方按钮那一棵树的形状打进日志：父容器类型、父容器的父容器、每个兄弟 View 的
     * 类型 / id / 可见性 / 尺寸，以及官方按钮自己的可见性 / 布局参数。
     * 只在第一次遇到某棵树时打（同一棵树不重复刷屏），一次日志就能看出按钮为什么不见。
     */
            /** Close exactly like dragging the bubble to the bottom dismiss target. */
    private static void dismissBubbleAsUserGesture(Object expandedView) {
        try {
            Object bubble = getField(expandedView, "mBubble");
            Object key = bubble != null ? getField(bubble, "mKey") : null;
            Object stackView = getField(expandedView, "mStackView");
            Object data = stackView != null ? getField(stackView, "mBubbleData") : null;
            if (data == null || !(key instanceof String)) {
                throw new IllegalStateException("BubbleData/key unavailable");
            }
            Method dismiss = null;
            for (Method method : data.getClass().getDeclaredMethods()) {
                if (!"dismissBubbleWithKey".equals(method.getName())
                        || method.getParameterCount() < 2
                        || method.getParameterTypes()[0] != int.class
                        || method.getParameterTypes()[method.getParameterCount() - 1] != String.class) {
                    continue;
                }
                method.setAccessible(true);
                dismiss = method;
                break;
            }
            if (dismiss == null) throw new NoSuchMethodException("dismissBubbleWithKey");
            Object[] args = new Object[dismiss.getParameterCount()];
            args[0] = 1; // BubbleData.DismissReason.USER_GESTURE on Android 17.
            for (int i = 1; i < args.length - 1; i++) {
                Class<?> type = dismiss.getParameterTypes()[i];
                args[i] = type.isPrimitive() ? primitiveDefault(type) : null;
            }
            args[args.length - 1] = key;
            dismiss.invoke(data, args);
            Log.i(TAG, "corner action: dismissed bubble key=" + key + " reason=USER_GESTURE");
        } catch (Throwable t) {
            Log.i(TAG, "corner action: dismiss bubble failed: " + t.getMessage(), t);
        }
    }

    private static Object primitiveDefault(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == char.class) return (char) 0;
        return null;
    }

    /** Legacy collapse helper retained for non-button callers. */
    private static void collapseBubbleExpandedView(Object expandedView) {
        // 收起小窗 = BubbleData.setExpanded(false)：把展开的小窗收回到贴边气泡列表。
        // BubbleStackView 在 Android 17 并没有直接的 mBubbleController 字段，改为用
        // expandedView.mStackView.mBubbleData 这个在 smali 里确认存在的字段，直接调
        // BubbleData.setExpanded(false)（官方收起展开窗的原子操作）。
        try {
            // 主路径：经 mTaskViewController.this$0 拿到 BubbleController 后收起（官方收起展开窗）。
            Object bubble = getField(expandedView, "mBubble");
            Object bubbleTaskView = bubble != null ? getField(bubble, "mBubbleTaskView") : null;
            Object taskView = bubbleTaskView != null ? getField(bubbleTaskView, "taskView") : null;
            Object taskViewController = taskView != null ? getField(taskView, "mTaskViewController") : null;
            Object collapse = null;
            try {
                // BubbleController 是 BubbleController$BubbleTaskViewController 的内部类，this$0 即 controller。
                if (taskViewController != null) {
                    Object controller = getField(taskViewController, "this$0");
                    if (controller != null) {
                        java.lang.reflect.Method m = findMethodSystemUi(controller.getClass(), "collapseStack");
                        if (m != null) { m.invoke(controller); collapse = m; }
                    }
                }
            } catch (Throwable ignored) { }
            if (collapse != null) {
                Log.i(TAG, "corner action: collapse stack invoked (controller)");
                return;
            }
            // 备用：expandedView.mStackView.mBubbleData.setExpanded(false)（官方收起展开窗的原子状态）。
            Object stackView = getField(expandedView, "mStackView");
            Object data = stackView != null ? getField(stackView, "mBubbleData") : null;
            java.lang.reflect.Method setExpanded = data != null
                    ? findMethod(data.getClass(), "setExpanded", boolean.class) : null;
            if (setExpanded != null) {
                setExpanded.invoke(data, false);
                Log.i(TAG, "corner action: collapse stack invoked (BubbleData.setExpanded(false))");
                return;
            }
            throw new IllegalStateException("no collapse entry available");
        } catch (Throwable t) {
            Log.i(TAG, "corner action: collapse stack failed: " + t.getMessage(), t);
        }
    }


    /**
     * 同时写 logcat 和 LSPosed 框架日志。
     * logcat 缓冲区会被冲掉，LSPosed 的 verbose 日志是独立的，两边都留一份才可靠。
     */
    private static volatile MoreBubbleHookModule sInstance;

    private static void xlog(String msg) {
        Log.i(TAG, msg);
        try {
            MoreBubbleHookModule m = sInstance;
            if (m != null) m.log(android.util.Log.INFO, TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    /** icon-blink3 判别日志：单个视图的类名与位置/可见性状态。 */
    private static String describeView(Object o) {
        if (!(o instanceof View)) return String.valueOf(o);
        View v = (View) o;
        return v.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(v))
                + "[tx=" + v.getTranslationX() + " ty=" + v.getTranslationY()
                + " alpha=" + v.getAlpha() + " vis=" + v.getVisibility()
                + " parent=" + (v.getParent() != null) + "]";
    }

    /** icon-blink10 判别日志：视图状态含 scale。 */
    private static String describeViewScale(Object o) {
        if (!(o instanceof View)) return String.valueOf(o);
        View v = (View) o;
        return v.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(v))
                + "[tx=" + v.getTranslationX() + " ty=" + v.getTranslationY()
                + " scale=" + v.getScaleX() + "/" + v.getScaleY()
                + " alpha=" + v.getAlpha() + " vis=" + v.getVisibility()
                + " parent=" + (v.getParent() != null) + "]";
    }

    /**
     * icon-blink10：被替代旧图标仍在容器时，拦截官方 updateBubblePositions。
     *
     * DEX 实证（SystemUI classes3）+ 1.68 真机录屏逐帧：
     * - BubbleStackView.getState() 把 numberOfBubbles 设为容器 childCount，
     *   含 overflow 图标与被替代隐藏的旧图标。
     * - ExpandedAnimationController.updateBubblePositions 非动画期按
     *   BubblePositioner.getExpandedBubbleXY(index, state) 给每个子视图
     *   spring TRANSLATION_X/Y；行起始按 numberOfBubbles 居中。
     * - 替换后 childCount 暂时多 1（新+旧+overflow），展开动画结束的
     *   end action 调 updateBubblePositions，整行被 spring 到多一个槽位的
     *   位置（1.68 实测新图标 tx 491.78 向 371.5 槽位左移、overflow
     *   tx 725.5 向 843.5 右移）；旧图标被 BubbleData 移除后
     *   onChildRemoved 再调 updateBubblePositions，整行又弹回终态。
     *   这就是 yong 看到的「图标位置会动一下」，与 scale 无关。
     * - 动画状态在 view tag 的 SpringAnimation（cancelAnimationsOnView
     *   可取消）与 path ObjectAnimator tag 中。
     *
     * 修法：旧图标还在容器时不走官方 spring，按排除旧图标后的计数与
     * 索引算官方终态 XY，取消保留图标（含 overflow）的全部动画后同帧
     * 直接落终态（tx/ty/scale/alpha/visibility），旧图标保持隐藏。
     * 无时间窗、无轮询、不钉位置；旧图标被官方移除后 childCount 恢复
     * 正确，后续 updateBubblePositions 走官方原路。普通展开飞入、切
     * 不同应用、收起动画不含被替代旧图标，不受影响。
     *
     * 返回 true 表示已处理（跳过官方 proceed）；任何前置条件不满足或
     * 计算失败返回 false，走官方原路。
     */
    private static boolean settleReplacedIconRow(Object controller) {
        try {
            if (sReplacedOldIcons.isEmpty()) return false;
            if (Boolean.TRUE.equals(getField(controller, "mAnimatingExpand"))
                    || Boolean.TRUE.equals(getField(controller, "mAnimatingCollapse"))) {
                // 官方此时直接 return、不启动 spring，无需拦截
                return false;
            }
            Object stack = getField(controller, "mBubbleStackView");
            Object container = getField(controller, "mLayout");
            if (!(container instanceof ViewGroup) && stack != null) {
                container = getField(stack, "mBubbleContainer");
            }
            Object positioner = getField(controller, "mPositioner");
            if (!(container instanceof ViewGroup) || stack == null || positioner == null) {
                return false;
            }
            ViewGroup vg = (ViewGroup) container;
            Object provider = getField(stack, "mExpandedBubble");
            Object curIcon = provider != null ? getField(provider, "mIconView") : null;
            java.util.List<View> replaced = new java.util.ArrayList<>();
            java.util.List<View> kept = new java.util.ArrayList<>();
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child != null && child != curIcon
                        && sReplacedOldIcons.contains(child)) {
                    replaced.add(child);
                } else if (child != null) {
                    kept.add(child);
                }
            }
            if (replaced.isEmpty() || kept.isEmpty()) return false;
            // 先算全部终态 XY，算不出来就走官方原路，不半途改状态
            Method getState = findMethodSystemUi(stack.getClass(), "getState");
            if (getState == null) return false;
            Object state = getState.invoke(stack);
            if (state == null) return false;
            Method getXY = findMethodSystemUi(positioner.getClass(),
                    "getExpandedBubbleXY", int.class, state.getClass());
            if (getXY == null) return false;
            java.lang.reflect.Field numField =
                    state.getClass().getDeclaredField("numberOfBubbles");
            numField.setAccessible(true);
            java.lang.reflect.Field selField =
                    state.getClass().getDeclaredField("selectedIndex");
            selField.setAccessible(true);
            int origNum = numField.getInt(state);
            int origSel = selField.getInt(state);
            int selAdjusted = origSel;
            if (origSel >= 0 && origSel < vg.getChildCount()) {
                int idx = kept.indexOf(vg.getChildAt(origSel));
                if (idx >= 0) selAdjusted = idx;
            }
            java.util.List<float[]> targets = new java.util.ArrayList<>();
            try {
                numField.setInt(state, kept.size());
                selField.setInt(state, selAdjusted);
                for (int i = 0; i < kept.size(); i++) {
                    Object xy = getXY.invoke(positioner, i, state);
                    if (!(xy instanceof android.graphics.PointF)) return false;
                    android.graphics.PointF p = (android.graphics.PointF) xy;
                    targets.add(new float[]{p.x, p.y});
                }
            } finally {
                numField.setInt(state, origNum);
                selField.setInt(state, origSel);
            }
            StringBuilder before = new StringBuilder();
            for (View v : kept) before.append(describeViewScale(v)).append(' ');
            for (View v : replaced) before.append("replaced=").append(describeViewScale(v)).append(' ');
            Method cancel = findMethodSystemUi(vg.getClass(),
                    "cancelAnimationsOnView", View.class);
            for (int i = 0; i < kept.size(); i++) {
                View v = kept.get(i);
                if (cancel != null) {
                    try { cancel.invoke(vg, v); } catch (Throwable ignored) {}
                }
                v.animate().cancel();
                v.setTranslationX(targets.get(i)[0]);
                v.setTranslationY(targets.get(i)[1]);
                v.setScaleX(1f);
                v.setScaleY(1f);
                v.setAlpha(1f);
                v.setVisibility(View.VISIBLE);
            }
            for (View old : replaced) {
                if (cancel != null) {
                    try { cancel.invoke(vg, old); } catch (Throwable ignored) {}
                }
                old.animate().cancel();
                old.setVisibility(View.INVISIBLE);
            }
            StringBuilder after = new StringBuilder();
            for (View v : kept) after.append(describeViewScale(v)).append(' ');
            xlog("icon-blink10: settle row childCount=" + vg.getChildCount()
                    + " kept=" + kept.size() + " replaced=" + replaced.size()
                    + " cancelled=spring+path via cancelAnimationsOnView"
                    + " before=[" + before + "] after=[" + after + "]");
            return true;
        } catch (Throwable t) {
            xlog("icon-blink10: settle failed, official path: " + t.getMessage());
            return false;
        }
    }

    /**
     * icon-blink11：同 owner 替换期间拦截官方 updatePointerPosition。
     *
     * 官方目标 x 按含被替代旧图标的 childCount 算槽位（见 hook 处
     * 注释），三角先落偏左位置、旧图标移除后再 animate 滑回。
     * 这里按排除旧图标后的计数与展开图标在保留列表中的索引算
     * 官方终态槽位，调官方 setPointerPosition(终态, onLeft, false)
     * 直接落位（padding/三角方向仍走官方逻辑），并 post 一个兜底
     * 取消可能已启动的 ViewPropertyAnimator 后按 mPointerPos
     * 重申落位，避免先前排队的 animate lambda 把三角再滑走。
     * 旧图标被官方移除后 replaced 为空，后续调用走官方原路
     * （目标已是终态，animate 也是原地不动）。
     *
     * 返回 true 表示已处理（跳过官方 proceed）；条件不满足或计算
     * 失败返回 false，走官方原路。
     */
    private static boolean settlePointerPosition(Object stack, boolean animate) {
        try {
            if (sReplacedOldIcons.isEmpty() || stack == null) return false;
            Object container = getField(stack, "mBubbleContainer");
            Object provider = getField(stack, "mExpandedBubble");
            Object positioner = getField(stack, "mPositioner");
            View curEv = currentExpandedView(stack);
            Object curIcon = provider != null ? getField(provider, "mIconView") : null;
            if (!(container instanceof ViewGroup) || provider == null
                    || positioner == null || curEv == null
                    || !(curIcon instanceof View)) {
                return false;
            }
            ViewGroup vg = (ViewGroup) container;
            java.util.List<View> replaced = new java.util.ArrayList<>();
            java.util.List<View> kept = new java.util.ArrayList<>();
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child != null && child != curIcon
                        && sReplacedOldIcons.contains(child)) {
                    replaced.add(child);
                } else if (child != null) {
                    kept.add(child);
                }
            }
            int keptIndex = kept.indexOf(curIcon);
            if (replaced.isEmpty() || keptIndex < 0) return false;
            Method getState = findMethodSystemUi(stack.getClass(), "getState");
            if (getState == null) return false;
            Object state = getState.invoke(stack);
            if (state == null) return false;
            Method getXY = findMethodSystemUi(positioner.getClass(),
                    "getExpandedBubbleXY", int.class, state.getClass());
            if (getXY == null) return false;
            java.lang.reflect.Field numField =
                    state.getClass().getDeclaredField("numberOfBubbles");
            numField.setAccessible(true);
            java.lang.reflect.Field selField =
                    state.getClass().getDeclaredField("selectedIndex");
            selField.setAccessible(true);
            int origNum = numField.getInt(state);
            int origSel = selField.getInt(state);
            float bubblePos;
            try {
                numField.setInt(state, kept.size());
                selField.setInt(state, keptIndex);
                Object xy = getXY.invoke(positioner, keptIndex, state);
                if (!(xy instanceof android.graphics.PointF)) return false;
                android.graphics.PointF p = (android.graphics.PointF) xy;
                Object vertical = invokeSystemUi(positioner, "showBubblesVertically");
                bubblePos = Boolean.TRUE.equals(vertical) ? p.y : p.x;
            } finally {
                numField.setInt(state, origNum);
                selField.setInt(state, origSel);
            }
            boolean onLeft = Boolean.TRUE.equals(
                    getField(stack, "mStackOnLeftOrWillBe"));
            Object pointerObj = getField(curEv, "mPointerView");
            View pointer = pointerObj instanceof View ? (View) pointerObj : null;
            String pointerBefore = describeViewScale(pointer);
            if (pointer != null) pointer.animate().cancel();
            Method setPointer = findMethodSystemUi(curEv.getClass(),
                    "setPointerPosition", float.class, boolean.class, boolean.class);
            if (setPointer == null) return false;
            setPointer.invoke(curEv, bubblePos, onLeft, false);
            // 兜底：官方 setPointerPosition 把落位 post 到下一帧，
            // 先前排队的 animate lambda 若已启动 animator，直接
            // setTranslation 会被动画逐帧覆盖；排在其后取消并按
            // mPointerPos 重申。展开窗已脱离容器（收起）则不复活。
            if (pointer != null) {
                curEv.post(() -> {
                    try {
                        if (curEv.getParent() == null) return;
                        pointer.animate().cancel();
                        Object pos = getField(curEv, "mPointerPos");
                        if (pos instanceof android.graphics.PointF) {
                            android.graphics.PointF pf =
                                    (android.graphics.PointF) pos;
                            pointer.setTranslationX(pf.x);
                            pointer.setTranslationY(pf.y);
                            pointer.setVisibility(View.VISIBLE);
                            xlog("icon-blink11: pointer settled tx=" + pf.x
                                    + " ty=" + pf.y
                                    + " pointer=" + describeViewScale(pointer));
                        }
                    } catch (Throwable ignored) {}
                });
            }
            xlog("icon-blink11: settle pointer animateArg=" + animate
                    + " childCount=" + vg.getChildCount()
                    + " kept=" + kept.size() + " replaced=" + replaced.size()
                    + " keptIndex=" + keptIndex
                    + " bubblePos=" + bubblePos
                    + " iconTx=" + ((View) curIcon).getTranslationX()
                    + " onLeft=" + onLeft
                    + " pointerBefore=" + pointerBefore);
            return true;
        } catch (Throwable t) {
            xlog("icon-blink11: settle pointer failed, official path: "
                    + t.getMessage());
            return false;
        }
    }

    /** icon-blink7：单个 expandedView 的揭示门控状态。 */
    private static final class RevealGate {
        long expandAt;      // 本次展开开始时刻（uptimeMillis），0=未展开
        long armedAt;       // 门控武装时刻，0=未武装
        long revealedAt;    // 最近一次内容就绪信号时刻
        boolean cold;       // 武装时任务未创建=冷启动，已存在=热启动
        Runnable timeout;   // 1.5s 超时兜底
        Runnable frameCallback; // icon-blink8：热启动帧回调恢复（两帧）
    }

    /** icon-blink7：expandedView -> 门控状态（弱引用，视图回收自动清）。 */
    private static final java.util.Map<View, RevealGate> sRevealGates =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * icon-blink9：已被同包名新图标替代的旧图标集合（弱引用）。
     * 1.64 同帧隐藏被官方 updateBubblePositions 改回 VISIBLE，图标行出现
     * 双图标重影；集合内图标在每次 updateBubblePositions 后持续重藏，
     * 直到官方真正移除（parent 为空时清理）或它重新成为当前展开图标
     * （移出集合、恢复正常）。只含被替代的旧实例，当前图标永不入集。
     */
    private static final java.util.Set<View> sReplacedOldIcons =
            java.util.Collections.synchronizedSet(
                    java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    /**
     * icon-blink9：updateBubblePositions 后持续隐藏被替代旧图标。
     * controller 为 ExpandedAnimationController，经 mBubbleStackView ->
     * mExpandedBubble -> mIconView 定位当前展开图标并豁免。
     */
    private static void rehideReplacedOldIcons(Object controller, String trigger) {
        try {
            if (sReplacedOldIcons.isEmpty()) return;
            Object stack = getField(controller, "mBubbleStackView");
            Object provider = stack != null ? getField(stack, "mExpandedBubble") : null;
            Object curIcon = provider != null ? getField(provider, "mIconView") : null;
            java.util.List<View> snapshot;
            synchronized (sReplacedOldIcons) {
                snapshot = new java.util.ArrayList<>(sReplacedOldIcons);
            }
            for (View old : snapshot) {
                if (old == curIcon) {
                    // 重新成为当前展开图标：移出集合，不再隐藏
                    sReplacedOldIcons.remove(old);
                    xlog("icon-blink9: old icon is current again, unregistered "
                            + describeView(old) + " trigger=" + trigger);
                    continue;
                }
                if (old.getParent() == null) {
                    // 官方已真正移除：清理登记，避免误伤后续同包名新气泡
                    sReplacedOldIcons.remove(old);
                    xlog("icon-blink9: old icon removed by system, unregistered "
                            + describeView(old) + " trigger=" + trigger);
                    continue;
                }
                if (old.getVisibility() == View.VISIBLE) {
                    old.animate().cancel();
                    old.setVisibility(View.INVISIBLE);
                    xlog("icon-blink9: re-hid old icon " + describeView(old)
                            + " trigger=" + trigger);
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * icon-blink9：同 owner 气泡替换（重建）的待无闪切换登记。
     * updateExpandedBubble 时旧窗仍在显示、新旧同包名同用户才登记；
     * animateSwitchBubbles（官方等新窗内容可见后调用）消费登记并强制
     * jumpcut。登记只活一次切换，过期或条件不满足直接丢弃走官方动画。
     */
    private static final class PendingSwap {
        View oldEv;
        View newEv;
        String pkg;
        String prevKey;
        String newKey;
        long at;
    }

    private static final java.util.Map<Object, PendingSwap> sPendingSwaps =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** provider 的 owner 标识：包名|用户。overflow 等无包名返回 null。 */
    private static String ownerOfProvider(Object provider) {
        if (provider == null) return null;
        Object pkg = getField(provider, "mPackageName");
        if (!(pkg instanceof String) || ((String) pkg).isEmpty()) return null;
        Object user = getField(provider, "mUser");
        return pkg + "|" + user;
    }

    private static void notePendingSeamlessSwap(Object stack, Object prevProvider,
                                                View prevEv, View curEv) {
        try {
            Object curProvider = getField(stack, "mExpandedBubble");
            String prevOwner = ownerOfProvider(prevProvider);
            String curOwner = ownerOfProvider(curProvider);
            // overflow 切入等无包名场景不是应用替换，静默不登记不记日志。
            if (prevOwner == null || curOwner == null) return;
            Object prevPkg = getField(prevProvider, "mPackageName");
            if (!prevOwner.equals(curOwner)) {
                xlog("icon-blink9: seamless swap skip reason=diff-owner"
                        + " prevOwner=" + prevOwner + " curOwner=" + curOwner);
                return;
            }
            boolean oldShowing = prevEv != null && prevEv.getParent() != null
                    && prevEv.getVisibility() == View.VISIBLE
                    && prevEv.getAlpha() >= 0.99f;
            if (!oldShowing) {
                xlog("icon-blink9: seamless swap skip reason=old-not-showing"
                        + " pkg=" + prevPkg + " oldEv=" + describeView(prevEv)
                        + " newEv=" + describeView(curEv));
                return;
            }
            PendingSwap p = new PendingSwap();
            p.oldEv = prevEv;
            p.newEv = curEv;
            p.pkg = String.valueOf(prevPkg);
            Object pk = getField(prevProvider, "mKey");
            Object nk = getField(curProvider, "mKey");
            p.prevKey = pk != null ? String.valueOf(pk) : null;
            p.newKey = nk != null ? String.valueOf(nk) : null;
            p.at = android.os.SystemClock.uptimeMillis();
            sPendingSwaps.put(stack, p);
            xlog("icon-blink9: seamless swap pending pkg=" + p.pkg
                    + " prevKey=" + p.prevKey + " newKey=" + p.newKey
                    + " oldEv=" + describeView(prevEv)
                    + " newEv=" + describeView(curEv)
                    + " newTaskId=" + expandedTaskId(curEv));
        } catch (Throwable ignored) {}
    }

    private static PendingSwap takePendingSeamlessSwap(Object stack) {
        try {
            return sPendingSwaps.remove(stack);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 强制 jumpcut 前的收窄条件，不满足返回原因（走官方交叉淡化）。 */
    private static String seamlessSwapSkipReason(PendingSwap p, View curEv) {
        // 官方内容等待上限 400ms 加表面同步，2s 外的登记视为过期残留。
        if (android.os.SystemClock.uptimeMillis() - p.at > 2000) return "stale";
        if (curEv == null || curEv != p.newEv) return "new-ev-mismatch";
        if (curEv.getParent() == null) return "new-ev-detached";
        if (expandedTaskId(curEv) <= 0) return "new-task-not-created";
        // 400ms 超时兜底路径内容可能仍未可见，此时 jumpcut 会同帧
        // 揭示空白表面，保持官方淡化。
        if (!Boolean.TRUE.equals(getField(curEv, "mIsContentVisible"))) {
            return "content-not-visible";
        }
        return null;
    }

    private static RevealGate revealGateOf(View expandedView) {
        synchronized (sRevealGates) {
            RevealGate g = sRevealGates.get(expandedView);
            if (g == null) {
                g = new RevealGate();
                sRevealGates.put(expandedView, g);
            }
            return g;
        }
    }

    /** icon-blink7：登记已见 expandedView，展开/收起时批量武装/复位。 */
    private static void registerExpandedView(View expandedView) {
        if (Boolean.TRUE.equals(getField(expandedView, "mIsOverflow"))) return;
        revealGateOf(expandedView);
    }

    /**
     * icon-blink8：provider（BubbleViewProvider）对应的 expandedView。
     * DEX 实证：接口有 getExpandedView()，Bubble 有 mExpandedView 字段。
     * provider 为 null 或两者都拿不到时返回 null（调用方跳过武装）。
     */
    private static View expandedViewOfProvider(Object provider) {
        if (provider == null) return null;
        Object ev = invokeSystemUi(provider, "getExpandedView");
        if (!(ev instanceof View)) ev = getField(provider, "mExpandedView");
        return ev instanceof View ? (View) ev : null;
    }

    /**
     * icon-blink8：stack 当前展开视图。DEX 实证：BubbleStackView 有
     * mExpandedBubble（BubbleViewProvider）字段与 getExpandedView() 方法。
     */
    private static View currentExpandedView(Object stack) {
        if (stack == null) return null;
        View ev = expandedViewOfProvider(getField(stack, "mExpandedBubble"));
        if (ev != null) return ev;
        Object direct = invokeSystemUi(stack, "getExpandedView");
        return direct instanceof View ? (View) direct : null;
    }

    private static boolean isRevealGateArmed(View expandedView) {
        synchronized (sRevealGates) {
            RevealGate g = sRevealGates.get(expandedView);
            return g != null && g.armedAt != 0;
        }
    }

    /** icon-blink7：记录本次展开开始时刻，供「本次展开尚未揭示」判定。 */
    private static void markExpandStart(View expandedView) {
        RevealGate g = revealGateOf(expandedView);
        synchronized (g) {
            g.expandAt = android.os.SystemClock.uptimeMillis();
        }
    }

    /** icon-blink6/7：expandedView 当前任务 id，未创建为 -1。 */
    private static int expandedTaskId(Object expandedView) {
        try {
            Object listener = getField(expandedView, "mTaskViewListener");
            Object id = listener != null ? getField(listener, "mTaskId") : null;
            return id instanceof Integer ? (Integer) id : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** icon-blink6：由 BubbleTaskViewListener 反查其 expandedView（回调 this$0）。 */
    private static Object expandedViewOfListener(Object listener) {
        try {
            Object callback = getField(listener, "mCallback");
            return callback != null ? getField(callback, "this$0") : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * icon-blink7：武装揭示门控——冷热都先把容器背景设透明，内容就绪
     * 信号到达才恢复；1.5s 超时兜底。已武装则不重复武装（不重置计时）。
     */
    private static void armRevealGate(View expandedView, String signal) {
        try {
            if (Boolean.TRUE.equals(getField(expandedView, "mIsOverflow"))) return;
            Object cont = getField(expandedView, "mExpandedViewContainer");
            if (!(cont instanceof View)) return;
            RevealGate g = revealGateOf(expandedView);
            int taskId = expandedTaskId(expandedView);
            synchronized (g) {
                if (g.armedAt != 0) return;
                g.armedAt = android.os.SystemClock.uptimeMillis();
                g.cold = taskId <= 0;
                if (g.expandAt == 0) g.expandAt = g.armedAt;
                Runnable timeout = () -> restoreExpandedBg(expandedView, "timeout-1500ms");
                g.timeout = timeout;
                expandedView.postDelayed(timeout, 1500);
                if (!g.cold) {
                    // icon-blink8 热启动：任务早已可见，就绪信号不会再
                    // 触发（1.66 实证等满超时、内容半透明）。改用帧回调：
                    // postOnAnimation 两帧后内容已上屏，恢复不透明背景，
                    // 官方 alpha 淡入在白背景之上完成、不再透出启动器，
                    // 也不叠加透明期。armedAt 作令牌，过期回调不恢复
                    // 下一次展开的门控。冷启动不走帧回调，仍等就绪信号。
                    final long token = g.armedAt;
                    Runnable secondFrame = () -> {
                        boolean current;
                        synchronized (g) {
                            current = g.armedAt == token;
                            if (current) g.frameCallback = null;
                        }
                        if (current) {
                            restoreExpandedBg(expandedView, "frame-callback");
                        }
                    };
                    Runnable firstFrame = () -> {
                        synchronized (g) {
                            if (g.armedAt != token) return;
                            g.frameCallback = secondFrame;
                        }
                        expandedView.postOnAnimation(secondFrame);
                    };
                    g.frameCallback = firstFrame;
                    expandedView.postOnAnimation(firstFrame);
                }
            }
            ((View) cont).setBackgroundColor(0);
            xlog("icon-blink6: hid expanded bg signal=" + signal
                    + " expandedView=" + describeView(expandedView));
            xlog("icon-blink7: gate armed signal=" + signal
                    + " taskId=" + taskId + " cold=" + g.cold
                    + " expandedView=" + describeView(expandedView));
            xlog("icon-blink8: gate armed signal=" + signal
                    + " taskId=" + taskId + " cold=" + g.cold
                    + " restorePath=" + (g.cold ? "ready-signal" : "frame-callback"));
        } catch (Throwable ignored) {}
    }

    /** icon-blink7：本次展开尚未揭示才武装，已揭示不重复藏背景。 */
    private static void armRevealGateIfNotRevealed(View expandedView, String signal) {
        try {
            RevealGate g = revealGateOf(expandedView);
            synchronized (g) {
                if (g.armedAt != 0) return;
                if (g.revealedAt > g.expandAt && g.expandAt != 0) {
                    xlog("icon-blink7: skip arm, already revealed this expand signal="
                            + signal + " taskId=" + expandedTaskId(expandedView));
                    return;
                }
            }
            armRevealGate(expandedView, signal);
        } catch (Throwable ignored) {}
    }

    /** icon-blink6/7：内容就绪后恢复容器浮动背景色，记录信号与耗时。 */
    private static void restoreExpandedBg(View expandedView, String signal) {
        try {
            RevealGate g = revealGateOf(expandedView);
            long now = android.os.SystemClock.uptimeMillis();
            long armedAt;
            boolean cold;
            synchronized (g) {
                armedAt = g.armedAt;
                cold = g.cold;
                g.revealedAt = now;
                g.armedAt = 0;
                if (g.timeout != null) {
                    expandedView.removeCallbacks(g.timeout);
                    g.timeout = null;
                }
                if (g.frameCallback != null) {
                    expandedView.removeCallbacks(g.frameCallback);
                    g.frameCallback = null;
                }
            }
            if (armedAt == 0) {
                // 门控未武装时就绪信号已到：记时序，证明信号相对展开的位置。
                xlog("icon-blink7: ready signal with no gate signal=" + signal
                        + " taskId=" + expandedTaskId(expandedView)
                        + " sinceExpandMs=" + (g.expandAt == 0 ? -1 : now - g.expandAt));
                return;
            }
            Object cont = getField(expandedView, "mExpandedViewContainer");
            Object color = getField(expandedView, "mBackgroundColorFloating");
            if (cont instanceof View && color instanceof Integer) {
                ((View) cont).setBackgroundColor((Integer) color);
            }
            xlog("icon-blink6: restored expanded bg signal=" + signal
                    + " expandedView=" + describeView(expandedView));
            xlog("icon-blink7: gate restored signal=" + signal
                    + " taskId=" + expandedTaskId(expandedView) + " cold=" + cold
                    + " gatedMs=" + (now - armedAt));
            xlog("icon-blink8: gate restored signal=" + signal
                    + " taskId=" + expandedTaskId(expandedView) + " cold=" + cold
                    + " gatedMs=" + (now - armedAt)
                    + " contentAlpha=" + expandedView.getAlpha());
        } catch (Throwable ignored) {}
    }

    /** icon-blink7：收起/任务隐藏时复位门控，背景恢复常显，下次展开重新武装。 */
    private static void resetRevealGate(View expandedView, String signal) {
        try {
            RevealGate g = revealGateOf(expandedView);
            boolean wasArmed;
            synchronized (g) {
                wasArmed = g.armedAt != 0;
                g.armedAt = 0;
                g.expandAt = 0;
                g.revealedAt = 0;
                if (g.timeout != null) {
                    expandedView.removeCallbacks(g.timeout);
                    g.timeout = null;
                }
                if (g.frameCallback != null) {
                    expandedView.removeCallbacks(g.frameCallback);
                    g.frameCallback = null;
                }
            }
            if (wasArmed) {
                Object cont = getField(expandedView, "mExpandedViewContainer");
                Object color = getField(expandedView, "mBackgroundColorFloating");
                if (cont instanceof View && color instanceof Integer) {
                    ((View) cont).setBackgroundColor((Integer) color);
                }
            }
            xlog("icon-blink7: gate reset signal=" + signal + " wasArmed=" + wasArmed
                    + " taskId=" + expandedTaskId(expandedView));
        } catch (Throwable ignored) {}
    }

    /** icon-blink3 判别日志：ExpandedAnimationController 所属 stack 的全部图标状态。 */
    private static String iconStatesOf(Object controller) {
        try {
            Object stack = getField(controller, "mBubbleStackView");
            Object container = stack != null ? getField(stack, "mBubbleContainer") : null;
            if (!(container instanceof ViewGroup)) return "icons=?";
            ViewGroup vg = (ViewGroup) container;
            StringBuilder sb = new StringBuilder("icons=[");
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (i > 0) sb.append(' ');
                sb.append(describeView(vg.getChildAt(i)));
            }
            return sb.append(']').toString();
        } catch (Throwable t) {
            return "icons=err:" + t.getMessage();
        }
    }

    /**
     * 同步设置 overflow 加号可见性。优先走 BubbleOverflow.setVisible（官方唯一入口），
     * 找不到时退回直接改 overflowBtn。返回是否成功。
     */
    private static boolean setOverflowPlusVisible(Object overflow, int visibility) {
        if (overflow == null) return false;
        try {
            Method setVisible = findMethodSystemUi(overflow.getClass(), "setVisible", int.class);
            if (setVisible != null) {
                setVisible.invoke(overflow, visibility);
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            Object btn = getField(overflow, "overflowBtn");
            if (btn instanceof View) {
                ((View) btn).setVisibility(visibility);
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Official Bubble -> fullscreen handoff, preserving the current task/page. */
    private static void expandBubbleFullscreen(Object expandedView) {
        Object overflow = null;
        try {
            Object bubble = getField(expandedView, "mBubble");
            Object bubbleTaskView = bubble != null ? getField(bubble, "mBubbleTaskView") : null;
            Object taskView = bubbleTaskView != null ? getField(bubbleTaskView, "taskView") : null;
            Object controller = taskView != null ? getField(taskView, "mTaskViewController") : null;
            Object taskController = controller != null ? getField(taskView, "mTaskViewTaskController") : null;
            if (controller == null || taskController == null) {
                throw new IllegalStateException("Bubble task view controller unavailable");
            }
            Method move = findMethod(controller.getClass(),
                    "moveTaskViewToFullscreen", taskController.getClass());
            if (move == null) throw new NoSuchMethodException("moveTaskViewToFullscreen");

            // 提交转换前同步隐藏 overflow 加号：官方要等收起动画结束才隐藏它，
            // 动画期间它会随图标列滑到贴边位置闪现。先置标志再隐藏，
            // setVisible hook 会拦下转换中途任何 VISIBLE 写入；
            // 下次 setExpanded(true) 时清标志、官方自动恢复加号。
            Object stackView = getField(expandedView, "mStackView");
            overflow = stackView != null ? getField(stackView, "mBubbleOverflow") : null;
            sSuppressOverflowPlus = true;
            boolean hidden = setOverflowPlusVisible(overflow, View.GONE);
            xlog("overflow plus: hidden before fullscreen submit=" + hidden);

            move.invoke(controller, taskController);
            Log.i(TAG, "corner action: official fullscreen handoff submitted");
        } catch (Throwable t) {
            // 提交失败：清标志并恢复加号，不能让它在展开状态下无故消失。
            if (sSuppressOverflowPlus) {
                sSuppressOverflowPlus = false;
                setOverflowPlusVisible(overflow, View.VISIBLE);
                xlog("overflow plus: suppression cleared after failed fullscreen submit");
            }
            Log.i(TAG, "corner action: official fullscreen handoff failed: " + t.getMessage(), t);
        }
    }


    /* Retained as a diagnostic fallback only; the corner button does not use it. */
    private static volatile long sLastCornerLaunchAt;

    /** Collapse the embedded bubble first, then launch its exact user/profile entry. */
    private static void launchBubbleApp(Object expandedView) {
        try {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - sLastCornerLaunchAt < 800L) return;
            sLastCornerLaunchAt = now;

            Object bubble = getField(expandedView, "mBubble");
            Object packageValue = bubble != null ? getField(bubble, "mPackageName") : null;
            Object userValue = bubble != null ? getField(bubble, "mUser") : null;
            if (!(packageValue instanceof String) || ((String) packageValue).trim().isEmpty()
                    || !(userValue instanceof UserHandle)) {
                throw new IllegalStateException("Bubble package/user unavailable");
            }
            String packageName = (String) packageValue;
            UserHandle user = (UserHandle) userValue;
            LauncherApps launcher = ((View) expandedView).getContext()
                    .getSystemService(LauncherApps.class);
            if (launcher == null) throw new IllegalStateException("LauncherApps unavailable");
            List<LauncherActivityInfo> activities = launcher.getActivityList(packageName, user);
            ComponentName target = null;
            if (activities != null) {
                for (LauncherActivityInfo activity : activities) {
                    if (activity == null || !user.equals(activity.getUser())) continue;
                    ComponentName component = activity.getComponentName();
                    if (component != null && packageName.equals(component.getPackageName())) {
                        target = component;
                        break;
                    }
                }
            }
            if (target == null) throw new IllegalStateException("No launcher entry for Bubble user");

            // LauncherApps accepts the request while the app is still embedded, but
            // Android 17 leaves that task behind the bubble window. Collapse first;
            // capture all launch data above because the view may be rebuilt/cleared.
            collapseBubbleExpandedView(expandedView);
            final ComponentName launchTarget = target;
            final UserHandle launchUser = user;
            final LauncherApps launchService = launcher;
            new android.os.Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    launchService.startMainActivity(launchTarget, launchUser, null, null);
                    Log.i(TAG, "corner action: launcher start submitted package="
                            + packageName + " user=" + userIdOf(launchUser));
                } catch (Throwable t) {
                    Log.i(TAG, "corner action: delayed launcher start failed: " + t.getMessage(), t);
                }
            }, 280L);
        } catch (Throwable t) {
            Log.i(TAG, "corner action: launcher start failed: " + t.getMessage(), t);
        }
    }

    private void hookLauncher(PackageLoadedParam param) {
        ClassLoader cl = mLauncherClassLoader;

        // Hook OverviewActionsView.onFinishInflate
        try {
            hook(cl.loadClass("com.android.quickstep.views.OverviewActionsView")
                    .getMethod("onFinishInflate")).intercept(chain -> {
                Object ret = chain.proceed();
                try {
                    Context ctx = ((View) chain.getThisObject()).getContext();
                    if (ModuleSettings.isActionBarEnabled(ctx))
                        injectBubbleButton(chain.getThisObject(), cl);
                } catch (Throwable t) { Log.e(TAG, "inject failed", t); }
                return ret;
            });
        } catch (Throwable t) { Log.e(TAG, "Hook onFinishInflate: " + t.getMessage()); }

        // Hook OverviewActionsView.onClick
        try {
            hook(cl.loadClass("com.android.quickstep.views.OverviewActionsView")
                    .getMethod("onClick", View.class)).intercept(chain -> {
                View v = (View) chain.getArg(0);
                if (v != null && bubbleButton != null && v.getId() == bubbleButton.getId()) {
                    onBubbleButtonClick((View) chain.getThisObject());
                    return null;
                }
                return chain.proceed();
            });
        } catch (Throwable t) { Log.e(TAG, "Hook onClick: " + t.getMessage()); }

        // Hook TaskMenuView.addMenuOptions
        try {
            hook(cl.loadClass("com.android.quickstep.views.TaskMenuView")
                    .getDeclaredMethod("addMenuOptions")).intercept(chain -> {
                chain.proceed();
                try {
                    Context ctx = ((View) chain.getThisObject()).getContext();
                    if (ModuleSettings.isMenuEnabled(ctx))
                        addBubbleMenuOption(chain.getThisObject(), cl);
                } catch (Throwable t) { Log.e(TAG, "addBubbleMenuOption: " + t.getMessage()); }
                return null;
            });
        } catch (Throwable t) { Log.e(TAG, "Hook addMenuOptions: " + t.getMessage()); }

        // 底角上滑轮盘（移植自 Z-Flow2）：hook Launcher 输入流（TouchInteractionHandler.onInputEvent）
        try {
            com.floatwindow.morebubblebutton.radial.RadialInputHook.INSTANCE.install(this, cl);
            Log.i(TAG, "radial input hook install requested");
        } catch (Throwable t) {
            Log.w(TAG, "radial input hook failed: " + t.getMessage());
        }
    }

    // ==================== 横屏气泡适配（Android 17） ====================
    //
    // 气泡里 freeform 任务的矩形完全由 BubblePositioner 的两个数决定：
    //   BubbleStackView.updateExpandedView()
    //     宽 = BubbleExpandedView.getContentWidth()
    //          → BubblePositioner.getTaskViewContentWidth()  = mScreenRect.width() - padding
    //     高 = min(getExpandedViewHeight(), getMaxExpandedViewHeight())
    //          → getMaxExpandedViewHeight() = mPositionRect.height() - 顶部/按钮/管理条
    //   TaskView.surfaceChanged() 用 TaskView 的 getBoundsOnScreen() 作为任务矩形
    //     → BubbleController$BubbleTaskViewController.setTaskBounds(controller, rect)
    //     → TaskViewTransitions.setTaskBounds → WCT.setBounds(task, rect)
    //
    // 手机竖屏时：宽 = 屏幕宽（1080），高 = 屏幕高（2400）→ 竖长条。
    // 横屏应用（screenOrientation=landscape 的游戏/视频）被塞进去，按横屏排版、
    // 按竖屏尺寸裁切，就成了「上半截有内容、下半截黑」。
    //
    // 做法：当展开的气泡是横屏应用、且系统是竖屏时，把「最大展开高度」压到
    // 「宽度 / 16 * 9」。这样气泡高度体系（updateHeight、getExpandedViewHeight、
    // getExpandedViewY）全部跟着变成 16:9 横矩形，而宽度仍然是系统算的屏幕宽。
    // 气泡外壳、底部按钮、收起、展开全屏保持官方逻辑。
    //
    // 旧版在 TaskViewTransitions.prepareActivityOptions 的 launch bounds 上做宽高互换，
    // 但那个矩形同时被 BubbleStackView 用来摆放 TaskView 自身，互换后气泡窗口也
    // 跟着变宽、溢出屏幕，所以没有效果。
    private void installLandscapeBubbleHooks(ClassLoader cl) {
        // 1. 记住 BubbleStackView 实例。判断「是不是横屏气泡」要拿 BubbleStackView
        //    上的 mExpandedBubble（Bubble.mPackageName），而 BubblePositioner 的
        //    方法里没有这个引用，只能通过它反查。
        //    真正要不要压高度在 getMaxExpandedViewHeight 的 hook 里实时判断
        //    （见 LandscapeBubble.isLandscapeBubbleNeeded）。
        try {
            Class<?> stackCls = cl.loadClass("com.android.wm.shell.bubbles.BubbleStackView");
            hook(stackCls.getMethod("updateExpandedView", boolean.class)).intercept(chain -> {
                try {
                    LandscapeBubble.rememberStackView(chain.getThisObject());
                } catch (Throwable t) {
                    Log.w(TAG, "landscape bubble: updateExpandedView hook: " + t.getMessage());
                }
                return chain.proceed();
            });
            Log.i(TAG, "landscape bubble: updateExpandedView hook installed");
        } catch (Throwable t) {
            Log.w(TAG, "landscape bubble: updateExpandedView hook failed: " + t.getMessage());
        }

        // 2. 把气泡的最大展开高度压到 16:9（宽度仍然是系统算的屏幕宽）。
        try {
            Class<?> posCls = cl.loadClass("com.android.wm.shell.bubbles.BubblePositioner");
            Method getMax = null;
            Method getWidth = null;
            for (Method m : posCls.getDeclaredMethods()) {
                if ("getMaxExpandedViewHeight".equals(m.getName()) && m.getParameterCount() == 1) getMax = m;
                if ("getTaskViewContentWidth".equals(m.getName()) && m.getParameterCount() == 1) getWidth = m;
            }
            if (getMax == null || getWidth == null) {
                Log.w(TAG, "landscape bubble: BubblePositioner size methods not found");
            } else {
                final Method widthMethod = getWidth;
                hook(getMax).intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        if (!(result instanceof Integer)) return result;
                        int original = (Integer) result;
                        // getTaskViewContentWidth 的参数是 isStackOnLeft，而
                        // getMaxExpandedViewHeight 的参数是 isOverflow，两者含义不同。
                        // 小屏（手机）下 padding 只跟 insets 有关，跟 stack 侧别无关，
                        // 所以这里固定传 false 拿到的宽度和系统实际用的一致。
                        Object widthResult = widthMethod.invoke(chain.getThisObject(), false);
                        int width = widthResult instanceof Integer ? (Integer) widthResult : 0;
                        int capped = LandscapeBubble.capHeightForLandscapeBubble(
                                sSystemUiContext, original, width);
                        if (capped != original) {
                            Log.i(TAG, "landscape bubble: max height " + original + " -> " + capped
                                    + " (width " + width + ")");
                        }
                        return capped;
                    } catch (Throwable t) {
                        Log.w(TAG, "landscape bubble: getMaxExpandedViewHeight hook: " + t.getMessage());
                        return result;
                    }
                });
                Log.i(TAG, "landscape bubble: getMaxExpandedViewHeight hook installed");
            }
        } catch (Throwable t) {
            Log.w(TAG, "landscape bubble: getMaxExpandedViewHeight hook failed: " + t.getMessage());
        }
    }


    // ==================== 操作栏按钮 ====================

    @SuppressLint("DiscouragedApi")
    private void injectBubbleButton(Object actionsView, ClassLoader cl) {
        Context ctx = ((View) actionsView).getContext();
        android.content.res.Resources res = ctx.getResources();
        String pkg = ctx.getPackageName();
        ViewGroup actionsParent = (ViewGroup) actionsView;

        Button btn = createBubbleButton(ctx, res, pkg);
        if (ModuleSettings.getPositionMode(ctx) == 1) {
            ensureSecondRow(actionsParent, btn, res, pkg);
        } else {
            addToActionButtons(actionsParent, btn, res, pkg);
        }
    }

    /** 设置页改了位置 / 模式后调用：把正在显示的按钮立刻挪过去。 */
    public static void applyPositionFromSettings(final Context ctx) {
        // 跟随模式没有独立行，位置就是系统原按钮的位置，不需要处理。
        final ViewGroup row = sSecondRow;
        if (row == null || row.getParent() == null) return;
        row.post(() -> {
            try {
                ViewGroup.LayoutParams raw = row.getLayoutParams();
                if (raw instanceof android.widget.FrameLayout.LayoutParams) {
                    layoutSecondRow(ctx, row, (android.widget.FrameLayout.LayoutParams) raw);
                }
            } catch (Throwable t) {
                Log.w(TAG, "applyPositionFromSettings: " + t.getMessage());
            }
        });
    }

    /**
     * 第二行模式：另起一行放在 action_buttons 下方，用 marginStart / bottomMargin
     * 把 X（0-100%）和 Y（0-100% → 0-48dp）映射成像素位置。
     */
    @SuppressLint("DiscouragedApi")
    private void ensureSecondRow(ViewGroup actionsParent, Button btn,
            android.content.res.Resources res, String pkg) {
        Context ctx = actionsParent.getContext();

        // 已经在第二行 → 只更新现有按钮，不重复添加
        if (sSecondRow != null && sSecondRow.getParent() == actionsParent) {
            for (int i = 0; i < sSecondRow.getChildCount(); i++) {
                View child = sSecondRow.getChildAt(i);
                if (child.getTag() != null && "bubble_button".equals(child.getTag().toString())) {
                    bubbleButton = child;
                    ViewGroup.LayoutParams lp = sSecondRow.getLayoutParams();
                    if (lp instanceof android.widget.FrameLayout.LayoutParams) {
                        layoutSecondRow(ctx, sSecondRow, (android.widget.FrameLayout.LayoutParams) lp);
                    }
                    return;
                }
            }
        } else if (sSecondRow != null) {
            // 换了宿主界面（视图重建），旧行已经不在树上了
            sSecondRow = null;
        }

        LinearLayout row = new LinearLayout(ctx);
        row.setTag("bubble_second_row");
        row.setOrientation(LinearLayout.HORIZONTAL);

        ViewGroup.MarginLayoutParams btnLp = new ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int spId = res.getIdentifier("overview_actions_button_spacing", "dimen", pkg);
        if (spId != 0) btnLp.setMarginStart(res.getDimensionPixelSize(spId));
        btn.setLayoutParams(btnLp);
        row.addView(btn);
        bubbleButton = btn;

        android.widget.FrameLayout.LayoutParams rowLp = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.gravity = android.view.Gravity.START | android.view.Gravity.BOTTOM;

        int abId = res.getIdentifier("action_buttons", "id", pkg);
        int insertIndex = 0;
        View abv = actionsParent.findViewById(abId);
        if (abv != null) insertIndex = actionsParent.indexOfChild(abv) + 1;
        actionsParent.addView(row, insertIndex, rowLp);
        sSecondRow = row;

        layoutSecondRow(ctx, row, rowLp);
        row.post(() -> layoutSecondRow(ctx, row,
                (android.widget.FrameLayout.LayoutParams) row.getLayoutParams()));

        // 透明度跟着原按钮栏走，切换动画时不会突然显形
        final View abRef = abv;
        row.post(() -> actionsParent.getViewTreeObserver().addOnPreDrawListener(
                new ViewTreeObserver.OnPreDrawListener() {
                    private int lastX = Integer.MIN_VALUE;
                    private int lastY = Integer.MIN_VALUE;

                    @Override public boolean onPreDraw() {
                        ViewGroup live = sSecondRow;
                        if (live == null || live.getWidth() <= 0) return true;
                        int px = ModuleSettings.getPosX(ctx);
                        int py = ModuleSettings.getPosY(ctx);
                        if (px != lastX || py != lastY) {
                            ViewGroup.LayoutParams lp = live.getLayoutParams();
                            if (lp instanceof android.widget.FrameLayout.LayoutParams) {
                                layoutSecondRow(ctx, live, (android.widget.FrameLayout.LayoutParams) lp);
                            }
                            lastX = px;
                            lastY = py;
                        }
                        if (abRef != null) live.setAlpha(abRef.getAlpha());
                        return true;
                    }
                }));
        Log.i(TAG, "bubble button placed on second row");
    }

    /** 把 X/Y 百分比换算成 margin，把整行摆到操作栏下方的第二行。 */
    private static void layoutSecondRow(Context ctx, ViewGroup row,
            android.widget.FrameLayout.LayoutParams lp) {
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        float density = dm.density;
        ViewGroup parent = (ViewGroup) row.getParent();
        if (parent == null) return;

        int parentWidth = parent.getWidth() > 0 ? parent.getWidth() : dm.widthPixels;
        int parentHeight = parent.getHeight() > 0 ? parent.getHeight() : dm.heightPixels;

        int rowWidth = row.getWidth() > 0 ? row.getWidth() : row.getMeasuredWidth();
        if (rowWidth <= 0 && row.getChildCount() > 0) rowWidth = row.getChildAt(0).getMeasuredWidth();
        int rowHeight = row.getHeight() > 0 ? row.getHeight() : row.getMeasuredHeight();

        // 底边基线：紧贴底部留 56dp（原操作栏的高度 + 间距）
        int baseTop = parentHeight - rowHeight - (int) (56 * density);
        // Y：0% 在基线，100% 再往上 48dp
        int up = (int) (Math.min(ModuleSettings.getPosY(ctx) * 1.4f, 100f) / 100f * (48 * density));
        lp.gravity = android.view.Gravity.START | android.view.Gravity.TOP;
        lp.topMargin = Math.max(0, baseTop - up);

        // X：0%=贴左，50%=居中，100%=贴右（减去图标左置造成的视觉偏移）
        int maxMargin = Math.max(0, parentWidth - rowWidth);
        int iconOffset = (int) (13 * density);
        int marginStart = (int) ((ModuleSettings.getPosX(ctx) / 100f) * maxMargin) - iconOffset;
        lp.setMarginStart(Math.max(0, Math.min(marginStart, maxMargin)));

        row.setLayoutParams(lp);
    }

    /**
     * 跟随模式：直接加到 action_buttons 末尾（跟随系统原有按钮的位置）。
     */
    @SuppressLint("DiscouragedApi")
    private void addToActionButtons(ViewGroup actionsParent, Button btn,
            android.content.res.Resources res, String pkg) {
        // 之前在第二行 → 先把那一行拆掉，避免两颗按钮同时出现
        if (sSecondRow != null) {
            if (bubbleButton != null && bubbleButton.getParent() == sSecondRow) {
                sSecondRow.removeView(bubbleButton);
            }
            if (sSecondRow.getParent() instanceof ViewGroup) {
                ((ViewGroup) sSecondRow.getParent()).removeView(sSecondRow);
            }
            sSecondRow = null;
        }

        int abId = res.getIdentifier("action_buttons", "id", pkg);
        LinearLayout actionButtons = (LinearLayout) actionsParent.findViewById(abId);
        if (actionButtons == null) return;

        // 去重
        for (int i = 0; i < actionButtons.getChildCount(); i++) {
            View child = actionButtons.getChildAt(i);
            if (child.getTag() != null && "bubble_button".equals(child.getTag().toString())) {
                bubbleButton = child;
                return;
            }
        }

        ViewGroup.MarginLayoutParams mlp = new ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int spId = res.getIdentifier("overview_actions_button_spacing", "dimen", pkg);
        if (spId != 0) mlp.setMarginStart(res.getDimensionPixelSize(spId));
        btn.setLayoutParams(mlp);
        actionButtons.addView(btn);
        bubbleButton = btn;

        // 捕获 RecentsView（从 actionsParent 的 parent 链查找）
        if (recentsViewInstance == null) {
            try {
                Class<?> rvCls = mLauncherClassLoader.loadClass(
                        "com.android.quickstep.views.RecentsView");
                View cur = actionsParent;
                while (cur != null) {
                    if (rvCls.isInstance(cur)) {
                        recentsViewInstance = cur;
                        Log.i(TAG, "Captured RecentsView in follow mode: " + cur);
                        break;
                    }
                    cur = (cur.getParent() instanceof View) ? (View) cur.getParent() : null;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Capture RecentsView failed: " + t.getMessage());
            }
        }

        Log.i(TAG, "Bubble button added to action_buttons (follow mode)");
    }

    private boolean isClearAllButton(View child) {
        try { return mLauncherClassLoader.loadClass("com.android.quickstep.views.ClearAllButton").isInstance(child); }
        catch (Throwable t) { return false; }
    }

    @SuppressLint("DiscouragedApi")
    private Button createBubbleButton(Context ctx, android.content.res.Resources res, String pkg) {
        int styleId = res.getIdentifier("OverviewActionButton.Blur", "style", pkg);
        if (styleId == 0) styleId = res.getIdentifier("OverviewActionButton", "style", pkg);
        Button btn = (styleId != 0) ? new Button(ctx, null, 0, styleId) : new Button(ctx);
        btn.setText("消息气泡");
        btn.setContentDescription("消息气泡");
        btn.setId(View.generateViewId());
        btn.setTag("bubble_button");

        // 图标
        int iconId = res.getIdentifier("ic_bubble_button", "drawable", pkg);
        if (iconId == 0) iconId = res.getIdentifier("ic_bubble_bar", "drawable", pkg);
        if (iconId != 0) {
            android.graphics.drawable.Drawable icon = res.getDrawable(iconId, null);
            if (icon != null) btn.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null);
        }

        btn.setOnClickListener(v -> onBubbleButtonClick((View) btn.getParent().getParent()));
        return btn;
    }

    private void updateBubbleVisibility(Object av) {}

    // ==================== 菜单项注入 ====================

    @SuppressLint("DiscouragedApi")
    private void addBubbleMenuOption(Object menuView, ClassLoader cl) {
        try {
            Context ctx = ((View) menuView).getContext();
            android.content.res.Resources res = ctx.getResources();
            String pkg = ctx.getPackageName();

            ViewGroup optionLayout = (ViewGroup) findMethod(menuView.getClass(), "getOptionLayout").invoke(menuView);
            Object taskContainer = findMethod(menuView.getClass(), "getTaskContainer").invoke(menuView);
            if (optionLayout == null || taskContainer == null) return;

            // 捕获 RecentsView
            try {
                Object tv = findMethod(menuView.getClass(), "getTaskView").invoke(menuView);
                if (tv != null) {
                    recentsViewInstance = findMethod(tv.getClass(), "getRecentsView").invoke(tv);
                    Log.i(TAG, "Captured RecentsView: " + recentsViewInstance);
                }
            } catch (Throwable ignored) {}

            ViewGroup menuItem = (ViewGroup) android.view.LayoutInflater.from(ctx)
                    .inflate(res.getIdentifier("task_view_menu_option", "layout", pkg), optionLayout, false);

            int bgId = res.getIdentifier("app_chip_menu_item_bg", "drawable", pkg);
            if (bgId != 0) menuItem.setBackground(res.getDrawable(bgId, ctx.getTheme()));

            int iconId = res.getIdentifier("ic_bubble_button", "drawable", pkg);
            if (iconId == 0) iconId = res.getIdentifier("ic_bubble_bar", "drawable", pkg);
            View iconView = menuItem.findViewById(res.getIdentifier("icon", "id", pkg));
            if (iconView != null && iconId != 0) {
                android.graphics.drawable.Drawable icon = res.getDrawable(iconId, ctx.getTheme());
                int tintId = res.getIdentifier("materialColorOnSurface", "color", pkg);
                if (tintId != 0) icon.setTint(res.getColor(tintId, ctx.getTheme()));
                iconView.setBackground(icon);
            }

            View tv = menuItem.findViewById(res.getIdentifier("text", "id", pkg));
            if (tv instanceof android.widget.TextView)
                ((android.widget.TextView) tv).setText("消息气泡");

            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) menuItem.getLayoutParams();
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            menuItem.setLayoutParams(lp);

            menuItem.setOnClickListener(v -> {
                try {
                    Object task = invoke(taskContainer, "getTask");
                    if (task == null) return;
                    Object key = getField(task, "key");
                    Intent intent = (Intent) getField(key, "baseIntent");
                    int userId = getField(key, "userId") != null ? (int) getField(key, "userId") : 0;
                    if (intent != null) {
                        findMethod(menuView.getClass(), "close", boolean.class).invoke(menuView, true);
                        bubbleCurrentTask(ctx, intent, task, userId);
                        new android.os.Handler(Looper.getMainLooper()).postDelayed(() -> dismissOverview(ctx), 200);
                    }
                } catch (Throwable t) { Log.e(TAG, "menu click: " + t.getMessage()); }
            });

            optionLayout.addView(menuItem);
        } catch (Throwable t) { Log.e(TAG, "addBubbleMenuOption: " + t.getMessage()); }
    }

    // ==================== 气泡触发 ====================

    private void onBubbleButtonClick(View actionsView) {
        Context ctx = actionsView.getContext();
        Object rv = recentsViewInstance;
        if (rv == null) rv = findRecentsViewFromHierarchy(actionsView);
        if (rv == null) { Log.w(TAG, "RecentsView not found"); return; }

        try {
            Object tv = findMethod(rv.getClass(), "getCurrentPageTaskView").invoke(rv);
            if (tv == null) return;
            List<?> tc = (List<?>) findMethod(tv.getClass(), "getTaskContainers").invoke(tv);
            if (tc == null || tc.isEmpty()) return;

            Object task = findMethod(tc.get(0).getClass(), "getTask").invoke(tc.get(0));
            Object key = getField(task, "key");
            Intent intent = (Intent) getField(key, "baseIntent");
            int userId = getField(key, "userId") != null ? (int) getField(key, "userId") : 0;
            if (intent == null) return;

            bubbleCurrentTask(ctx, intent, task, userId);
            new android.os.Handler(Looper.getMainLooper()).postDelayed(() -> dismissOverview(ctx), 200);
        } catch (Throwable t) { Log.e(TAG, "onBubbleButtonClick: " + t.getMessage()); }
    }

    private boolean bubbleCurrentTask(Context ctx, Intent taskIntent, Object task, int userId) {
        try {
            Class<?> proxyCls = mLauncherClassLoader.loadClass("com.android.quickstep.SystemUiProxy");
            Object ds = proxyCls.getField("INSTANCE").get(null);
            Object proxy = ds.getClass().getMethod("get", Context.class).invoke(ds, ctx.getApplicationContext());
            if (proxy == null) return false;

            Intent bIntent = new Intent(taskIntent);
            // Always ensure package is set (BubbleData.getOrCreateBubble needs intent.getPackage())
            if (bIntent.getPackage() == null && bIntent.getComponent() != null)
                bIntent.setPackage(bIntent.getComponent().getPackageName());

            // Set the exact top component for precise bubble targeting (for deep-linked / secondary activities)
            try {
                Object topComponent = invoke(task, "getTopComponent");
                String className = (String) invoke(topComponent, "getClassName");
                if (className != null && bIntent.getPackage() != null) {
                    bIntent.setComponent(new ComponentName(bIntent.getPackage(), className));
                }
            } catch (Throwable ignored) {}

            Object userHandle = mLauncherClassLoader.loadClass("android.os.UserHandle")
                    .getMethod("of", int.class).invoke(null, userId);

            Class<?> epCls = mLauncherClassLoader.loadClass("com.android.wm.shell.shared.bubbles.logging.EntryPoint");
            Object ep = null;
            for (Object e : (Object[]) epCls.getDeclaredField("$VALUES").get(null))
                if ("NOTIFICATION".equals(e.toString())) { ep = e; break; }

            for (Method m : proxy.getClass().getMethods())
                if (m.getName().equals("showAppBubble")) {
                    m.invoke(proxy, bIntent, userHandle, ep, null);
                    Log.i(TAG, "showAppBubble OK");
                    return true;
                }
        } catch (Throwable t) { Log.e(TAG, "bubbleCurrentTask: " + t.getMessage()); }
        return false;
    }

    private Object findRecentsViewFromHierarchy(View view) {
        try {
            Class<?> rvCls = mLauncherClassLoader.loadClass("com.android.quickstep.views.RecentsView");
            // 先从 parent 链查找
            View cur = view;
            while (cur != null) {
                if (rvCls.isInstance(cur)) { recentsViewInstance = cur; return cur; }
                cur = (cur.getParent() instanceof View) ? (View) cur.getParent() : null;
            }
            // parent 链找不到，从 rootView 递归搜索
            View root = view.getRootView();
            if (root != null) {
                cur = findInTree(root, rvCls);
                if (cur != null) { recentsViewInstance = cur; return cur; }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private View findInTree(View view, Class<?> cls) {
        if (cls.isInstance(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View f = findInTree(vg.getChildAt(i), cls);
                if (f != null) return f;
            }
        }
        return null;
    }

    private void dismissOverview(Context ctx) {
        try {
            if (recentsViewInstance != null) {
                Object sm = findMethod(recentsViewInstance.getClass(), "getStateManager").invoke(recentsViewInstance);
                if (sm != null) {
                    findMethod(sm.getClass(), "moveToRestState").invoke(sm);
                    Log.i(TAG, "dismissed via moveToRestState");
                    return;
                }
            }
            Runtime.getRuntime().exec(new String[]{"am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME"});
            Log.i(TAG, "dismissed via am start HOME");
        } catch (Throwable t) { Log.e(TAG, "dismiss: " + t.getMessage()); }
    }

    // ==================== 工具方法 ====================

    private static Object getFieldSystemUi(Object obj, String name) {
        try { java.lang.reflect.Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true); return f.get(obj); }
        catch (Throwable t) { return null; }
    }

    private static Object invokeSystemUi(Object obj, String method) {
        try { Method m = findMethodSystemUi(obj.getClass(), method); return m != null ? m.invoke(obj) : null; }
        catch (Throwable t) { return null; }
    }

    private static java.lang.reflect.Field findFieldSystemUi(Class<?> c, String n) {
        while (c != null) { try { return c.getDeclaredField(n); } catch (NoSuchFieldException e) { c = c.getSuperclass(); } } return null;
    }

    private static Method findMethodSystemUi(Class<?> c, String n, Class<?>... p) {
        while (c != null) { try { Method m = c.getDeclaredMethod(n, p); m.setAccessible(true); return m; } catch (NoSuchMethodException e) { c = c.getSuperclass(); } } return null;
    }

    private static void showToast(Context ctx, String msg) {
        new android.os.Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show());
    }

    private static View findViewByTag(View view, String tag) {
        if (tag.equals(view.getTag())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findViewByTag(vg.getChildAt(i), tag);
                if (found != null) return found;
            }
        }
        return null;
    }
}
