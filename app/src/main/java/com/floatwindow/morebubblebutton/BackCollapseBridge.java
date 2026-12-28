package com.floatwindow.morebubblebutton;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 「根页面返回贴边收起」双侧桥。
 *
 * <p>背景：Telegram 这类应用注册了预测性返回回调，气泡小窗里触发返回手势时，
 * 应用内返回只是弹页面栈（不 finish），退到根页面再返回才 finish 根 Activity，
 * 官方 {@code onBackPressedOnTaskRoot -> collapseStack} 通道走不到，结果是直接退出。
 *
 * <p>做法：模块同时进 SystemUI 和 system_server（作用域 android）两个进程。
 * SystemUI 在气泡展开时把气泡 taskId 上报给 system_server；system_server 记录
 * 最近一次返回手势/返回键的时间，并在 {@code ActivityRecord.finishIfPossible}
 * 处判定：气泡任务的根 Activity、reason=app-request、且刚发生过返回时，
 * 中止这次 finish，改发广播让 SystemUI 把气泡收起贴边。关闭小窗走 dismiss/remove
 * task，reason 不同，不会被拦。
 *
 * <p>所有反射都容错：任何一环拿不到就放行原 finish（宁可退出，不可卡死），
 * 并打 {@code back-collapse:} 前缀日志方便真机排查。
 */
public final class BackCollapseBridge {
    private static final String TAG = "MoreBubbleModule";

    /** SystemUI -> system_server：上报当前展开气泡的 taskId。 */
    public static final String ACTION_REGISTER_BUBBLE_TASK =
            "com.floatwindow.morebubblebutton.action.REGISTER_BUBBLE_TASK";
    /** system_server -> SystemUI：根页面返回被拦截，请收起贴边。 */
    public static final String ACTION_COLLAPSE_BUBBLE_BACK =
            "com.floatwindow.morebubblebutton.action.COLLAPSE_BUBBLE_BACK";
    public static final String EXTRA_TASK_ID = "taskId";
    public static final String EXTRA_PACKAGE = "packageName";
    public static final String EXTRA_ENABLED = "backCollapseEnabled";

    /** 返回手势发生后多久内的 finish 才算「返回触发的退出」。 */
    private static final long BACK_WINDOW_MS = 2000L;
    /** 气泡任务注册表条目有效期：过期视为气泡已不在，避免误拦同 taskId 复用。 */
    private static final long REGISTRY_TTL_MS = 10 * 60 * 1000L;
    /** SystemUI 上报去重：同 taskId 30 秒内只报一次（updateManageButton 调用很频繁）。 */
    private static final long REGISTER_DEDUPE_MS = 30 * 1000L;

    private BackCollapseBridge() {}

    private static void blog(String msg) {
        Log.i(TAG, "back-collapse: " + msg);
    }

    // ==================== system_server 侧 ====================

    /** taskId -> 上报时间（uptimeMillis）。 */
    private static final Map<Integer, Long> sBubbleTasks = new ConcurrentHashMap<>();
    /** 最近一次返回手势/返回键时间（uptimeMillis），0 = 已消费/无。 */
    private static final AtomicLong sLastBackAt = new AtomicLong(0L);
    /** SystemUI 上报时捎带的开关值；null = 还没收到过上报。 */
    private static volatile Boolean sEnabledFromSystemUi;
    private static volatile Context sSystemContext;
    private static volatile boolean sRegisterReceiverStarted;
    private static volatile boolean sRegisterReceiverDone;

    /** 返回手势（BackNavigationController.startBackNavigation）时调用。 */
    static void noteBackGesture(String source) {
        sLastBackAt.set(SystemClock.uptimeMillis());
        blog("back noted source=" + source);
        ensureRegisterReceiver();
    }

    /** 返回键事件时调用（只认 KEYCODE_BACK 的 ACTION_DOWN）。 */
    static void noteBackKeyEvent(Object arg) {
        if (!(arg instanceof KeyEvent)) return;
        KeyEvent event = (KeyEvent) arg;
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                && event.getAction() == KeyEvent.ACTION_DOWN) {
            noteBackGesture("key");
        }
    }

    /**
     * system_server 里拿 Context 并注册上报接收器。onPackageLoaded 早期
     * ActivityThread 可能还没就绪，所以起后台线程重试，不要在 WM 锁里做这事。
     */
    static void ensureRegisterReceiver() {
        if (sRegisterReceiverDone || sRegisterReceiverStarted) return;
        sRegisterReceiverStarted = true;
        new Thread(() -> {
            for (int attempt = 0; attempt < 60 && !sRegisterReceiverDone; attempt++) {
                try {
                    Context ctx = systemContext();
                    if (ctx != null) {
                        IntentFilter filter = new IntentFilter(ACTION_REGISTER_BUBBLE_TASK);
                        ctx.registerReceiver(new RegisterReceiver(), filter,
                                Context.RECEIVER_EXPORTED);
                        sRegisterReceiverDone = true;
                        blog("register receiver installed in system_server");
                        return;
                    }
                } catch (Throwable t) {
                    blog("register receiver attempt failed: " + t);
                }
                try { Thread.sleep(2000L); } catch (InterruptedException ignored) {}
            }
            sRegisterReceiverStarted = false;
            blog("register receiver gave up after retries");
        }, "MoreBubbleBackCollapse").start();
    }

    private static Context systemContext() {
        Context cached = sSystemContext;
        if (cached != null) return cached;
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return null;
            Object ctx = activityThread.getMethod("getSystemContext").invoke(thread);
            if (ctx instanceof Context) {
                sSystemContext = (Context) ctx;
                return sSystemContext;
            }
        } catch (Throwable t) {
            blog("system context unavailable: " + t);
        }
        return null;
    }

    private static final class RegisterReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_REGISTER_BUBBLE_TASK.equals(intent.getAction())) return;
            String sender = null;
            try { sender = getSentFromPackage(); } catch (Throwable ignored) {}
            if (sender != null && !"com.android.systemui".equals(sender)) {
                blog("register rejected from " + sender);
                return;
            }
            int taskId = intent.getIntExtra(EXTRA_TASK_ID, -1);
            if (taskId < 0) {
                blog("register without taskId from " + sender);
                return;
            }
            if (intent.hasExtra(EXTRA_ENABLED)) {
                sEnabledFromSystemUi = intent.getBooleanExtra(EXTRA_ENABLED, true);
            }
            pruneRegistry();
            sBubbleTasks.put(taskId, SystemClock.uptimeMillis());
            blog("bubble task registered taskId=" + taskId
                    + " pkg=" + intent.getStringExtra(EXTRA_PACKAGE)
                    + " sender=" + sender + " registry=" + sBubbleTasks.keySet());
        }
    }

    private static void pruneRegistry() {
        long now = SystemClock.uptimeMillis();
        for (Map.Entry<Integer, Long> e : sBubbleTasks.entrySet()) {
            if (now - e.getValue() > REGISTRY_TTL_MS) sBubbleTasks.remove(e.getKey());
        }
    }

    private static boolean isEnabledInSystemServer() {
        Boolean fromSystemUi = sEnabledFromSystemUi;
        if (fromSystemUi != null) return fromSystemUi;
        try {
            Context ctx = systemContext();
            if (ctx != null) return ModuleSettings.isBackCollapseEnabled(ctx);
        } catch (Throwable t) {
            blog("settings read in system_server failed, default on: " + t);
        }
        return true;
    }

    /**
     * finishIfPossible 判定。全部条件满足时返回要收起的 taskId，否则 -1（放行）。
     * 这里只判定不消费返回标记；广播发送成功后由 {@link #consumeBackMark()} 消费。
     */
    static int evaluateFinish(Object activityRecord, List<Object> args) {
        try {
            if (sBubbleTasks.isEmpty()) return -1;
            String reason = extractReason(args);
            Object task = invokeNoArg(activityRecord, "getTask");
            if (task == null) task = readField(activityRecord, "mTask");
            int taskId = task != null ? readTaskId(task) : -1;
            Long registeredAt = taskId >= 0 ? sBubbleTasks.get(taskId) : null;
            boolean inRegistry = registeredAt != null
                    && SystemClock.uptimeMillis() - registeredAt <= REGISTRY_TTL_MS;
            boolean appRequest = reason != null && reason.contains("app-request");
            if (!inRegistry && !appRequest) return -1;

            boolean root = task != null && isRootActivity(activityRecord, task);
            long backAt = sLastBackAt.get();
            long sinceBack = backAt == 0L ? -1L : SystemClock.uptimeMillis() - backAt;
            boolean enabled = isEnabledInSystemServer();
            String component = describeComponent(activityRecord);

            boolean intercept = enabled && inRegistry && root && appRequest
                    && sinceBack >= 0L && sinceBack <= BACK_WINDOW_MS;
            // 只在注册表内或 app-request 根 Activity 时打日志，避免刷屏。
            if (inRegistry || (appRequest && root)) {
                blog("finish evaluate taskId=" + taskId + " component=" + component
                        + " reason=" + reason + " root=" + root
                        + " inRegistry=" + inRegistry + " enabled=" + enabled
                        + " sinceBackMs=" + sinceBack + " intercept=" + intercept);
            }
            if (reason == null && inRegistry) {
                blog("finish reason unavailable, passing through taskId=" + taskId);
            }
            return intercept ? taskId : -1;
        } catch (Throwable t) {
            blog("finish evaluate failed, passing through: " + t);
            return -1;
        }
    }

    static void consumeBackMark() {
        sLastBackAt.set(0L);
    }

    /** 发广播让 SystemUI 收起。发送失败返回 false，调用方应放行 finish。 */
    static boolean sendCollapseBroadcast(int taskId) {
        try {
            Context ctx = systemContext();
            if (ctx == null) {
                blog("collapse broadcast skipped: no system context taskId=" + taskId);
                return false;
            }
            Intent intent = new Intent(ACTION_COLLAPSE_BUBBLE_BACK);
            intent.setPackage("com.android.systemui");
            intent.putExtra(EXTRA_TASK_ID, taskId);
            // finishIfPossible 多半在 WM 全局锁里被调用，广播投递丢到后台线程，
            // 避免在锁里做 binder 调用；收起晚几十毫秒无妨，finish 已被中止。
            new Thread(() -> {
                try {
                    ctx.sendBroadcast(intent);
                    blog("collapse broadcast sent taskId=" + taskId);
                } catch (Throwable t) {
                    blog("collapse broadcast failed taskId=" + taskId + ": " + t);
                }
            }, "MoreBubbleBackCollapseSend").start();
            return true;
        } catch (Throwable t) {
            blog("collapse broadcast failed taskId=" + taskId + ": " + t);
            return false;
        }
    }

    private static String extractReason(List<Object> args) {
        if (args == null) return null;
        String first = null;
        for (Object arg : args) {
            if (arg instanceof String) {
                if (((String) arg).contains("app-request")) return (String) arg;
                if (first == null) first = (String) arg;
            }
        }
        return first;
    }

    private static int readTaskId(Object task) {
        Object value = readField(task, "mTaskId");
        if (value instanceof Integer) return (Integer) value;
        value = invokeNoArg(task, "getTaskId");
        if (value instanceof Integer) return (Integer) value;
        return -1;
    }

    private static boolean isRootActivity(Object activityRecord, Object task) {
        Object root = invokeNoArg(task, "getRootActivity");
        if (root != null) return root == activityRecord;
        root = invokeNoArg(task, "getRootNonFinishingActivity");
        if (root != null) return root == activityRecord;
        root = readField(task, "mRootActivity");
        if (root != null) return root == activityRecord;
        try {
            Method getChildAt = findMethod(task.getClass(), "getChildAt", int.class);
            if (getChildAt != null) return getChildAt.invoke(task, 0) == activityRecord;
        } catch (Throwable ignored) {}
        return false;
    }

    private static String describeComponent(Object activityRecord) {
        Object component = readField(activityRecord, "mActivityComponent");
        if (component != null) return String.valueOf(component);
        Object pkg = readField(activityRecord, "packageName");
        if (pkg != null) return String.valueOf(pkg);
        return String.valueOf(activityRecord);
    }

    // ==================== SystemUI 侧 ====================

    private static volatile WeakReference<Object> sExpandedViewRef;
    private static volatile WeakReference<Object> sBubblesManagerRef;
    private static volatile boolean sCollapseReceiverRegistered;
    private static volatile int sLastRegisteredTaskId = -1;
    private static volatile long sLastRegisteredAt;
    private static volatile Boolean sLastRegisteredEnabled;
    /**
     * taskId 重试链：updateManageButtonIfExists 在任务创建/attach 之前就被调用，
     * 那时 mBubble.mTaskId 还是 INVALID、controller.mTaskInfo 还是 null（1.57 真机
     * 日志实证），必须延迟重读。同一 expandedView 只允许一条链，成功/超时后移除。
     */
    private static final long[] TASK_ID_RETRY_DELAYS_MS = {300L, 800L, 1500L, 3000L, 5000L};
    private static final Map<Object, Object> sRetryChains =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** BubblesManager 构造后调用：存 manager 弱引用并注册收起接收器（幂等）。 */
    static void attachSystemUi(Context ctx, Object bubblesManager) {
        if (bubblesManager != null) sBubblesManagerRef = new WeakReference<>(bubblesManager);
        if (ctx == null || sCollapseReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter(ACTION_COLLAPSE_BUBBLE_BACK);
            ctx.registerReceiver(new CollapseReceiver(), filter, Context.RECEIVER_EXPORTED);
            sCollapseReceiverRegistered = true;
            blog("collapse receiver registered in SystemUI");
        } catch (Throwable t) {
            blog("collapse receiver register failed: " + t);
        }
    }

    /**
     * updateManageButtonIfExists 后调用：捕获 expandedView 并上报气泡 taskId。
     *
     * <p>taskId 不在 BubbleExpandedView 上（真机 SystemUI APK 实证无 mTaskId 字段），
     * 在 Bubble.mTaskId 上，经 expandedView.mBubble 读。overflow drawer 的
     * expandedView 没有 mBubble，属正常，静默跳过。
     *
     * <p>捕获时机通常早于任务创建：mBubble 在、但 mTaskId 还是 INVALID、
     * mTaskInfo 还是 null。此时安排延迟重试链重读，拿到有效 taskId 立即上报。
     */
    static void captureExpandedView(Object expandedView) {
        if (expandedView == null) return;
        sExpandedViewRef = new WeakReference<>(expandedView);
        if (readField(expandedView, "mBubble") == null) return;
        if (tryRegisterBubbleTask(expandedView) > 0) return;
        startTaskIdRetryChain(expandedView);
    }

    /**
     * 尝试读 taskId 并上报。成功（含 30 秒去重命中）返回 taskId，失败返回 -1，
     * 不打失败日志（由重试链统一打首次/最终失败）。
     */
    private static int tryRegisterBubbleTask(Object expandedView) {
        try {
            int taskId = readBubbleTaskId(expandedView);
            if (taskId <= 0) return -1;
            if (!(expandedView instanceof View)) return -1;
            Context ctx = ((View) expandedView).getContext();
            if (ctx == null) return -1;
            boolean enabled = ModuleSettings.isBackCollapseEnabled(ctx);
            long now = SystemClock.uptimeMillis();
            // 开关变化时绕过去重，尽快把新值同步给 system_server，
            // 否则关掉开关后 system_server 还会拦 finish 却不收起。
            if (taskId == sLastRegisteredTaskId
                    && Boolean.valueOf(enabled).equals(sLastRegisteredEnabled)
                    && now - sLastRegisteredAt < REGISTER_DEDUPE_MS) {
                return taskId;
            }
            String pkg = readBubblePackage(expandedView);
            Intent intent = new Intent(ACTION_REGISTER_BUBBLE_TASK);
            intent.setPackage("android");
            intent.putExtra(EXTRA_TASK_ID, taskId);
            intent.putExtra(EXTRA_PACKAGE, pkg);
            intent.putExtra(EXTRA_ENABLED, enabled);
            ctx.sendBroadcast(intent);
            sLastRegisteredTaskId = taskId;
            sLastRegisteredAt = now;
            sLastRegisteredEnabled = enabled;
            blog("register broadcast sent taskId=" + taskId + " pkg=" + pkg);
            return taskId;
        } catch (Throwable t) {
            sLastTaskIdFailReason = "exception: " + t;
            return -1;
        }
    }

    /** 同一 expandedView 只起一条重试链；首次失败打一条日志。 */
    private static void startTaskIdRetryChain(Object expandedView) {
        Object token = new Object();
        synchronized (sRetryChains) {
            if (sRetryChains.containsKey(expandedView)) return;
            sRetryChains.put(expandedView, token);
        }
        blog("capture expandedView: taskId unavailable (" + sLastTaskIdFailReason
                + "), will retry");
        for (int i = 0; i < TASK_ID_RETRY_DELAYS_MS.length; i++) {
            final boolean last = i == TASK_ID_RETRY_DELAYS_MS.length - 1;
            Runnable step = () -> {
                synchronized (sRetryChains) {
                    if (sRetryChains.get(expandedView) != token) return;
                }
                if (readField(expandedView, "mBubble") == null) {
                    // 气泡已被移除/复用为 overflow，静默结束链。
                    removeRetryChain(expandedView, token);
                    return;
                }
                if (tryRegisterBubbleTask(expandedView) > 0) {
                    removeRetryChain(expandedView, token);
                    return;
                }
                if (last) {
                    removeRetryChain(expandedView, token);
                    blog("capture expandedView: taskId still unavailable after retries ("
                            + sLastTaskIdFailReason + ")");
                }
            };
            if (expandedView instanceof View) {
                ((View) expandedView).postDelayed(step, TASK_ID_RETRY_DELAYS_MS[i]);
            } else {
                new Handler(Looper.getMainLooper())
                        .postDelayed(step, TASK_ID_RETRY_DELAYS_MS[i]);
            }
        }
    }

    private static void removeRetryChain(Object expandedView, Object token) {
        synchronized (sRetryChains) {
            if (sRetryChains.get(expandedView) == token) sRetryChains.remove(expandedView);
        }
    }

    /** 最近一次 readBubbleTaskId 失败原因，供去重日志用。 */
    private static volatile String sLastTaskIdFailReason;

    /**
     * 读气泡 taskId，顺序：mBubble.mTaskId → mBubble.getTaskId() →
     * mBubble.mBubbleTaskView.taskView 的 controller.mTaskInfo.taskId。
     * 值 ≤0 视为无效；全失败返回 -1 并记失败原因。
     */
    private static int readBubbleTaskId(Object expandedView) {
        Object bubble = readField(expandedView, "mBubble");
        if (bubble == null) {
            sLastTaskIdFailReason = "no mBubble";
            return -1;
        }
        int taskId = asPositiveInt(readField(bubble, "mTaskId"));
        if (taskId > 0) return taskId;
        taskId = asPositiveInt(invokeNoArg(bubble, "getTaskId"));
        if (taskId > 0) return taskId;
        Object bubbleTaskView = readField(bubble, "mBubbleTaskView");
        Object taskView = bubbleTaskView != null ? readField(bubbleTaskView, "taskView") : null;
        Object controller = taskView != null
                ? readField(taskView, "mTaskViewTaskController") : null;
        if (controller == null && taskView != null) {
            controller = readField(taskView, "mTaskViewController");
        }
        Object taskInfo = controller != null ? readField(controller, "mTaskInfo") : null;
        // mTaskInfo 是 ActivityManager.RunningTaskInfo，taskId 为 public 字段。
        taskId = asPositiveInt(readField(taskInfo, "taskId"));
        if (taskId > 0) return taskId;
        sLastTaskIdFailReason = "mBubble.mTaskId/getTaskId/taskInfo.taskId all unavailable"
                + " bubbleTaskView=" + (bubbleTaskView != null)
                + " taskView=" + (taskView != null)
                + " controller=" + (controller != null)
                + " taskInfo=" + (taskInfo != null);
        return -1;
    }

    private static int asPositiveInt(Object value) {
        return value instanceof Integer && (Integer) value > 0 ? (Integer) value : -1;
    }

    private static String readBubblePackage(Object expandedView) {
        Object bubble = readField(expandedView, "mBubble");
        if (bubble == null) return null;
        Object pkg = invokeNoArg(bubble, "getPackageName");
        if (pkg instanceof String) return (String) pkg;
        pkg = readField(bubble, "mPackageName");
        return pkg instanceof String ? (String) pkg : null;
    }

    private static final class CollapseReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_COLLAPSE_BUBBLE_BACK.equals(intent.getAction())) return;
            String sender = null;
            try { sender = getSentFromPackage(); } catch (Throwable ignored) {}
            if (sender != null && !"android".equals(sender)) {
                blog("collapse rejected from " + sender);
                return;
            }
            int taskId = intent.getIntExtra(EXTRA_TASK_ID, -1);
            if (!ModuleSettings.isBackCollapseEnabled(context)) {
                blog("collapse ignored (disabled in settings) taskId=" + taskId);
                return;
            }
            blog("collapse requested taskId=" + taskId + " sender=" + sender);
            new Handler(Looper.getMainLooper()).post(() -> {
                Object expandedView = sExpandedViewRef != null ? sExpandedViewRef.get() : null;
                if (expandedView != null) {
                    MoreBubbleHookModule.collapseBubbleExpandedView(expandedView);
                    return;
                }
                Object manager = sBubblesManagerRef != null ? sBubblesManagerRef.get() : null;
                if (manager != null) {
                    MoreBubbleHookModule.collapseViaBubblesManager(manager);
                } else {
                    blog("collapse failed: no expandedView or BubblesManager");
                }
            });
        }
    }

    // ==================== 反射工具（容错） ====================

    private static Object readField(Object obj, String name) {
        if (obj == null) return null;
        Class<?> cls = obj.getClass();
        while (cls != null) {
            try {
                Field field = cls.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(obj);
            } catch (NoSuchFieldException e) {
                cls = cls.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Object invokeNoArg(Object obj, String name) {
        if (obj == null) return null;
        try {
            Method method = findMethod(obj.getClass(), name);
            return method != null ? method.invoke(obj) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        while (cls != null) {
            try {
                Method method = cls.getDeclaredMethod(name, params);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException e) {
                cls = cls.getSuperclass();
            }
        }
        return null;
    }
}
