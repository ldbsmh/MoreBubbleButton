package com.floatwindow.morebubblebutton;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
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
 * <p>背景：注册了预测性返回回调的应用，气泡小窗里触发返回手势时，应用内返回
 * 只是弹页面栈（不 finish），退到根页面再返回才 finish 根 Activity，官方
 * {@code onBackPressedOnTaskRoot -> collapseStack} 通道走不到，结果是直接退出。
 *
 * <p>做法：模块同时进 SystemUI 和 system_server（作用域 android）两个进程。
 * SystemUI 在气泡展开时把气泡 taskId 上报给 system_server；system_server 记录
 * 最近一次返回手势/返回键的时间，并在 {@code ActivityRecord.finishIfPossible}
 * 处判定：开关开、气泡任务的根 Activity、reason 含 app-request、且刚发生过
 * 返回时，中止这次 finish，改发广播让 SystemUI 把气泡收起贴边。关闭小窗走
 * dismiss/remove task，reason 不同，不会被拦。判定不写死任何应用包名，
 * 注册表来自气泡任务本身，分身/多用户靠 taskId 天然区分。
 *
 * <p>上一轮（1.56–1.58，已回退）从未生效的确定性断点：注册接收器时起新线程
 * 调 {@code ActivityThread.currentActivityThread()} 取 Context，该方法是
 * ThreadLocal，新线程里恒为 null，接收器从未装上、注册表永远为空。本版改走
 * {@code AppGlobals.getInitialApplication()}（静态字段，不走 ThreadLocal，
 * 任意线程可取；zorn framework.jar 样本实证存在），重试链挂主 Looper。
 *
 * <p>可观测性：system_server 侧日志在真机日志工具里看不到（uid 1000），所以
 * 每一环都发 ack 回执广播给 SystemUI，SystemUI 侧统一打
 * {@code back-collapse-ack:} 日志。回执失败只丢日志，绝不影响 finish 放行：
 * 所有反射与广播都容错，任何一环拿不到就放行原 finish（宁可退出，不可卡死）。
 *
 * <p>1.72 真机零 ack 后的补强：每次 register 附带 ping 探活；发出 register/ping
 * 后数秒仍无任何 ack 时，SystemUI 侧打明确警告（先查 LSPosed system 作用域
 * 是否勾选并完整重启——只重启 SystemUI 时 system_server 里没有模块）。
 *
 * <p>1.73 真机系统卡死后的非阻塞改造（1.74）：hook 安装延迟到启动基本完成；
 * ack 广播全部异步到专用线程，调用线程只入队；finish 判定零 Provider 查询
 * （开关只认 SystemUI 上报值）、零同步广播、反射句柄缓存；Context 只用已
 * 缓存引用，删除强行创建 system context 的路径；判定单次超 50ms 自禁用。
 */
public final class BackCollapseBridge {
    private static final String TAG = "MoreBubbleModule";

    /** SystemUI -> system_server：上报当前展开气泡的 taskId。 */
    public static final String ACTION_REGISTER_BUBBLE_TASK =
            "com.floatwindow.morebubblebutton.action.REGISTER_BUBBLE_TASK";
    /** SystemUI -> system_server：探活，请求回执当前状态。 */
    public static final String ACTION_PING =
            "com.floatwindow.morebubblebutton.action.BACK_COLLAPSE_PING";
    /** system_server -> SystemUI：根页面返回被拦截，请收起贴边。 */
    public static final String ACTION_COLLAPSE_BUBBLE_BACK =
            "com.floatwindow.morebubblebutton.action.COLLAPSE_BUBBLE_BACK";
    /** system_server -> SystemUI：全链回执，SystemUI 侧打 back-collapse-ack: 日志。 */
    public static final String ACTION_ACK =
            "com.floatwindow.morebubblebutton.action.BACK_COLLAPSE_ACK";
    public static final String EXTRA_TASK_ID = "taskId";
    public static final String EXTRA_PACKAGE = "packageName";
    public static final String EXTRA_ENABLED = "backCollapseEnabled";
    public static final String EXTRA_ACK_MSG = "ackMsg";

    /** 返回手势发生后多久内的 finish 才算「返回触发的退出」。 */
    private static final long BACK_WINDOW_MS = 2000L;
    /** 气泡任务注册表条目有效期：过期视为气泡已不在，避免误拦同 taskId 复用。 */
    private static final long REGISTRY_TTL_MS = 10 * 60 * 1000L;
    /** SystemUI 上报去重：同 taskId 30 秒内只报一次（updateManageButton 调用很频繁）。 */
    private static final long REGISTER_DEDUPE_MS = 30 * 1000L;
    /** 非关键 finish 判定回执节流间隔，防刷屏；关键决定（注册表内/拦截）必打。 */
    private static final long EVAL_ACK_THROTTLE_MS = 3000L;
    /** 返回打点回执节流间隔。 */
    private static final long BACK_ACK_THROTTLE_MS = 500L;
    /** 发出 register/ping 后多久无 ack 打警告。 */
    private static final long NO_ACK_WARN_DELAY_MS = 4000L;
    /** 无 ack 警告节流间隔，防刷屏。 */
    private static final long NO_ACK_WARN_THROTTLE_MS = 60 * 1000L;
    /** register 附带 ping 的节流间隔（register 本身 30 秒去重，ping 不必更密）。 */
    private static final long PING_THROTTLE_MS = 10 * 1000L;

    private BackCollapseBridge() {}

    /** SystemUI 侧日志（真机可见）。 */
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
    private static volatile boolean sRegisterReceiverDone;
    private static volatile String sHookSummary = "hooks not installed yet";
    private static volatile long sLastEvalAckAt;
    private static volatile long sLastBackAckAt;
    /** ack 专用单线程：任何调用线程（WM 锁/输入分发/主线程）只入队不发广播。 */
    private static volatile Handler sAckHandler;
    /** 接收器安装只调度一次，防重试链叠加。 */
    private static final java.util.concurrent.atomic.AtomicBoolean sReceiverScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 自禁用看门狗：判定路径一旦出现长阻塞，本进程内永久停用拦截。 */
    private static volatile boolean sSelfDisabled;

    /** hook 安装完成后调用：记录计数并回执（SystemUI 未就绪时回执会丢，注册/探活回执会带全状态）。 */
    static void noteHooksInstalled(String summary) {
        sHookSummary = summary;
        ack("loaded " + summary);
    }

    /**
     * 发 ack 回执给 SystemUI（异步）：调用线程只入队，广播在专用线程发。
     * 1.73 卡死教训：旧版在 finishIfPossible（WM 全局锁内）、
     * startBackNavigation、interceptKeyBeforeDispatching 等路径同步
     * sendBroadcast，binder 进 AMS 与 WM 锁存在锁序反转风险。
     * Context 只用已缓存引用，拿不到就丢弃，绝不在热路径现取。
     */
    private static void ack(String msg) {
        try {
            Handler handler = ackHandler();
            if (handler == null) return;
            handler.post(() -> {
                try {
                    Context ctx = sSystemContext;
                    if (ctx == null) return;
                    Intent intent = new Intent(ACTION_ACK);
                    intent.setPackage("com.android.systemui");
                    intent.putExtra(EXTRA_ACK_MSG, msg);
                    ctx.sendBroadcast(intent);
                } catch (Throwable ignored) {
                    // 回执失败不得影响任何原逻辑。
                }
            });
        } catch (Throwable ignored) {}
    }

    private static Handler ackHandler() {
        Handler handler = sAckHandler;
        if (handler != null) return handler;
        synchronized (BackCollapseBridge.class) {
            if (sAckHandler == null) {
                HandlerThread thread = new HandlerThread("MoreBubbleBackCollapseAck");
                thread.setDaemon(true);
                thread.start();
                sAckHandler = new Handler(thread.getLooper());
            }
            return sAckHandler;
        }
    }

    private static String statusSummary() {
        return sHookSummary
                + " receiverInstalled=" + sRegisterReceiverDone
                + " registry=" + sBubbleTasks.keySet()
                + " enabledFromSystemUi=" + sEnabledFromSystemUi;
    }

    /** 返回手势（BackNavigationController.startBackNavigation）时调用。 */
    static void noteBackGesture(String source) {
        long now = SystemClock.uptimeMillis();
        sLastBackAt.set(now);
        if (now - sLastBackAckAt >= BACK_ACK_THROTTLE_MS) {
            sLastBackAckAt = now;
            ack("back noted source=" + source);
        }
        // 不在此处 ensureRegisterReceiver：返回路径零额外工作，
        // 接收器由延迟初始化统一安装。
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
     * system_server 里拿 Context 并注册上报接收器。重试链挂主 Looper Handler，
     * 不起新线程：上一轮在新线程里调 ThreadLocal 的 currentActivityThread()
     * 恒为 null，接收器从未装上。Context 主路径 AppGlobals 静态字段，
     * 任意线程可取；早期还没就绪时主 Looper 延迟重试。
     */
    static void ensureRegisterReceiver() {
        if (sRegisterReceiverDone) return;
        if (!sReceiverScheduled.compareAndSet(false, true)) return;
        // 接收器注册与回调都放在 ack 专用线程，不占 system_server 主线程，
        // 也不依赖主 Looper 是否已 prepare。重试在同一线程延迟进行，只此一条链。
        Handler handler = ackHandler();
        if (handler == null) return;
        handler.post(new Runnable() {
            private int attempt;

            @Override
            public void run() {
                if (sRegisterReceiverDone) return;
                try {
                    Context ctx = sSystemContext;
                    if (ctx != null) {
                        IntentFilter filter = new IntentFilter();
                        filter.addAction(ACTION_REGISTER_BUBBLE_TASK);
                        filter.addAction(ACTION_PING);
                        ctx.registerReceiver(new RegisterReceiver(), filter,
                                null, handler, Context.RECEIVER_EXPORTED);
                        sRegisterReceiverDone = true;
                        ack("receiver installed " + statusSummary());
                        return;
                    }
                } catch (Throwable t) {
                    ack("receiver install attempt failed attempt=" + attempt + " err=" + t);
                }
                // Context 还没捕获到：先尝试捕获（本线程，非热路径），再延迟重试。
                captureSystemContext();
                if (++attempt < 30) {
                    handler.postDelayed(this, 2000L);
                } else {
                    ack("receiver install gave up after retries " + statusSummary());
                }
            }
        });
    }

    /**
     * system_server 的 Context。主路径 AppGlobals.getInitialApplication()
     * （静态字段 sInitialApplication，不走 ThreadLocal）；备用
     * ActivityThread.currentApplication()（主线程调用时才可能非 null）。
     * 拿到后缓存，后续 WM 线程等任意线程直接用缓存，不再碰 ThreadLocal。
     */
    /**
     * 捕获并缓存 system_server Context。只在延迟初始化线程与接收器重试链
     * （非热路径）调用。只用静态字段/已就绪的 Application 两条路径；
     * 1.73 的 getSystemContext()/ContextImpl.createSystemContext() 路径已删除：
     * 启动早期强行创建 system context 会触发资源加载，与启动流程相撞。
     */
    static void captureSystemContext() {
        if (sSystemContext != null) return;
        try {
            Class<?> appGlobals = Class.forName("android.app.AppGlobals");
            Object app = appGlobals.getMethod("getInitialApplication").invoke(null);
            if (app instanceof Context) {
                sSystemContext = (Context) app;
                return;
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                sSystemContext = (Context) app;
            }
        } catch (Throwable ignored) {}
    }

    /** 只返回已缓存 Context，绝不现取（热路径零反射、零阻塞）。 */
    private static Context systemContext() {
        return sSystemContext;
    }

    private static final class RegisterReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String sender = null;
            try { sender = getSentFromPackage(); } catch (Throwable ignored) {}
            if (sender != null && !"com.android.systemui".equals(sender)) {
                ack("register rejected from=" + sender);
                return;
            }
            if (ACTION_PING.equals(intent.getAction())) {
                ack("ping received sender=" + sender + " " + statusSummary());
                return;
            }
            if (!ACTION_REGISTER_BUBBLE_TASK.equals(intent.getAction())) return;
            int taskId = intent.getIntExtra(EXTRA_TASK_ID, -1);
            if (taskId < 0) {
                ack("register without taskId sender=" + sender);
                return;
            }
            if (intent.hasExtra(EXTRA_ENABLED)) {
                sEnabledFromSystemUi = intent.getBooleanExtra(EXTRA_ENABLED, false);
            }
            pruneRegistry();
            sBubbleTasks.put(taskId, SystemClock.uptimeMillis());
            ack("register received taskId=" + taskId
                    + " sender=" + sender
                    + " pkg=" + intent.getStringExtra(EXTRA_PACKAGE)
                    + " enabled=" + sEnabledFromSystemUi
                    + " registry=" + sBubbleTasks.keySet());
        }
    }

    private static void pruneRegistry() {
        long now = SystemClock.uptimeMillis();
        for (Map.Entry<Integer, Long> e : sBubbleTasks.entrySet()) {
            if (now - e.getValue() > REGISTRY_TTL_MS) sBubbleTasks.remove(e.getKey());
        }
    }

    private static boolean isEnabledInSystemServer() {
        // 只认 SystemUI 上报捎带的开关值。1.73 在此回退到
        // ModuleSettings.isBackCollapseEnabled -> ContentResolver.query
        // 模块 Provider，发生在 finishIfPossible 的 WM 锁内：binder 跨进程
        // 查询 + synchronized 静态锁，是最可能的卡死点之一。未收到上报
        // 一律默认关，不拦截。
        Boolean fromSystemUi = sEnabledFromSystemUi;
        return fromSystemUi != null && fromSystemUi;
    }

    /**
     * finishIfPossible 判定。全部条件满足时返回要收起的 taskId，否则 -1（放行）。
     * 这里只判定不消费返回标记；广播发送成功后由 {@link #consumeBackMark()} 消费。
     * 判定全字段回执 SystemUI：关键决定（注册表内、或 app-request 根 Activity）
     * 必打，其余节流。开关关时照打判定、intercept=false reason=switch-off。
     */
    static int evaluateFinish(Object activityRecord, List<Object> args) {
        if (sSelfDisabled) return -1;
        long startNs = System.nanoTime();
        try {
            String reason = extractReason(args);
            Object task = invokeNoArg(activityRecord, "getTask");
            if (task == null) task = readField(activityRecord, "mTask");
            int taskId = task != null ? readTaskId(task) : -1;
            Long registeredAt = taskId >= 0 ? sBubbleTasks.get(taskId) : null;
            boolean inRegistry = registeredAt != null
                    && SystemClock.uptimeMillis() - registeredAt <= REGISTRY_TTL_MS;
            boolean appRequest = reason != null && reason.contains("app-request");
            boolean root = task != null && isRootActivity(activityRecord, task);
            long backAt = sLastBackAt.get();
            long sinceBack = backAt == 0L ? -1L : SystemClock.uptimeMillis() - backAt;
            boolean enabled = isEnabledInSystemServer();

            boolean intercept = enabled && inRegistry && root && appRequest
                    && sinceBack >= 0L && sinceBack <= BACK_WINDOW_MS;
            String decision;
            if (intercept) decision = "intercept";
            else if (!enabled) decision = "switch-off";
            else if (!inRegistry) decision = "not-in-registry";
            else if (!root) decision = "not-root";
            else if (!appRequest) decision = "not-app-request";
            else if (sinceBack < 0L) decision = "no-back-mark";
            else decision = "back-window-expired";

            boolean keyDecision = intercept || inRegistry || (appRequest && root);
            long now = SystemClock.uptimeMillis();
            if (keyDecision || now - sLastEvalAckAt >= EVAL_ACK_THROTTLE_MS) {
                sLastEvalAckAt = now;
                ack("finish evaluate taskId=" + taskId
                        + " component=" + describeComponent(activityRecord)
                        + " reason=" + reason + " root=" + root
                        + " inRegistry=" + inRegistry + " enabled=" + enabled
                        + " sinceBackMs=" + sinceBack
                        + " intercept=" + intercept + " decision=" + decision
                        + " registry=" + sBubbleTasks.keySet());
            }
            return intercept ? taskId : -1;
        } catch (Throwable t) {
            ack("finish evaluate failed, passing through err=" + t);
            return -1;
        } finally {
            // 看门狗：判定在 WM 锁内执行，单次超过 50ms 说明路径上有阻塞，
            // 立即自禁用拦截（本进程内），宁可功能失效不可再卡系统。
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            if (elapsedMs > 50L && !sSelfDisabled) {
                sSelfDisabled = true;
                ack("SELF-DISABLED evaluateFinish took " + elapsedMs
                        + "ms, interception off for this process");
            }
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
                ack("collapse requested but no system context, passing through taskId=" + taskId);
                return false;
            }
            Intent intent = new Intent(ACTION_COLLAPSE_BUBBLE_BACK);
            intent.setPackage("com.android.systemui");
            intent.putExtra(EXTRA_TASK_ID, taskId);
            // finishIfPossible 多半在 WM 全局锁里被调用，广播投递丢到后台线程，
            // 避免在锁里做 binder 调用；收起晚几十毫秒无妨，finish 已被中止。
            // Context 用缓存的静态引用，不在子线程碰 ThreadLocal。
            new Thread(() -> {
                try {
                    ctx.sendBroadcast(intent);
                    ack("collapse requested taskId=" + taskId);
                } catch (Throwable t) {
                    ack("collapse broadcast failed taskId=" + taskId + " err=" + t);
                }
            }, "MoreBubbleBackCollapseSend").start();
            return true;
        } catch (Throwable t) {
            ack("collapse broadcast failed taskId=" + taskId + " err=" + t);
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
    private static volatile boolean sSystemUiReceiverRegistered;
    private static volatile int sLastRegisteredTaskId = -1;
    private static volatile long sLastRegisteredAt;
    private static volatile Boolean sLastRegisteredEnabled;
    /** 是否收到过任一 system_server ack；收到后取消无 ack 警告。 */
    private static volatile boolean sAckReceived;
    /** finish 拦截后延迟收起，等预测性返回动画收尾（见 SystemUiReceiver）。 */
    private static final long COLLAPSE_DELAY_MS = 450L;
    private static final java.util.Set<Integer> sPendingCollapseTaskIds =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static volatile long sLastPingAt;
    private static volatile long sLastNoAckWarnAt;
    /**
     * taskId 重试链：updateManageButtonIfExists 在任务创建/attach 之前就被调用，
     * 那时 mBubble.mTaskId 还是 INVALID、controller.mTaskInfo 还是 null（真机
     * 日志实证），必须延迟重读。同一 expandedView 只允许一条链，成功/超时后移除。
     */
    private static final long[] TASK_ID_RETRY_DELAYS_MS = {300L, 800L, 1500L, 3000L, 5000L};
    private static final Map<Object, Object> sRetryChains =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** BubblesManager 构造后调用：存 manager 弱引用、注册收起/回执接收器并探活（幂等）。 */
    static void attachSystemUi(Context ctx, Object bubblesManager) {
        if (bubblesManager != null) sBubblesManagerRef = new WeakReference<>(bubblesManager);
        if (ctx == null || sSystemUiReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_COLLAPSE_BUBBLE_BACK);
            filter.addAction(ACTION_ACK);
            ctx.registerReceiver(new SystemUiReceiver(), filter, Context.RECEIVER_EXPORTED);
            sSystemUiReceiverRegistered = true;
            blog("collapse/ack receiver registered in SystemUI");
            // 探活：system_server 接收器装好则回执全状态；无回执即作用域/接收器未生效。
            sendPing(ctx, "attach");
        } catch (Throwable t) {
            blog("collapse/ack receiver register failed: " + t);
        }
    }

    /**
     * 发 ping 探活（节流）并安排无 ack 警告检查。register 附带 ping 的意义：
     * ping 有回执而 register 没有，说明断点在 register 路径本身；两者都无回执，
     * 说明 system_server 整环未通（作用域/重启/接收器/投递）。
     */
    private static void sendPing(Context ctx, String why) {
        try {
            long now = SystemClock.uptimeMillis();
            if (now - sLastPingAt < PING_THROTTLE_MS) return;
            sLastPingAt = now;
            Intent ping = new Intent(ACTION_PING);
            ping.setPackage("android");
            ctx.sendBroadcast(ping);
            blog("ping sent to system_server (" + why + ")");
            scheduleNoAckWarning("ping");
        } catch (Throwable t) {
            blog("ping send failed: " + t);
        }
    }

    /**
     * 发出 register/ping 后延迟检查：仍无任何 ack 就打明确警告（节流）。
     * 这是 1.72 真机零 ack 时缺的那行日志——当时只能看到 register sent，
     * 看不出该查作用域/重启还是查接收器/投递。
     */
    private static void scheduleNoAckWarning(String what) {
        if (sAckReceived) return;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (sAckReceived) return;
            long now = SystemClock.uptimeMillis();
            if (now - sLastNoAckWarnAt < NO_ACK_WARN_THROTTLE_MS) return;
            sLastNoAckWarnAt = now;
            blog("WARNING no ack from system_server within "
                    + (NO_ACK_WARN_DELAY_MS / 1000) + "s after " + what
                    + ": check LSPosed scope includes system (system framework)"
                    + " and the device was fully rebooted (restarting SystemUI alone"
                    + " does not load the module into system_server); if scope and"
                    + " reboot are confirmed, the receiver install or broadcast"
                    + " delivery in system_server is broken");
        }, NO_ACK_WARN_DELAY_MS);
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
            blog("register broadcast sent taskId=" + taskId + " pkg=" + pkg
                    + " enabled=" + enabled);
            // 附带探活 + 无 ack 警告：register 本身应触发 register received 回执，
            // ping 回执可区分「register 路径断」与「system_server 整环未通」。
            sendPing(ctx, "with register");
            scheduleNoAckWarning("register");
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

    private static final class SystemUiReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String sender = null;
            try { sender = getSentFromPackage(); } catch (Throwable ignored) {}
            if (sender != null && !"android".equals(sender)) {
                blog("broadcast rejected from " + sender + " action=" + intent.getAction());
                return;
            }
            if (ACTION_ACK.equals(intent.getAction())) {
                sAckReceived = true;
                Log.i(TAG, "back-collapse-ack: " + intent.getStringExtra(EXTRA_ACK_MSG)
                        + " sender=" + sender);
                return;
            }
            if (!ACTION_COLLAPSE_BUBBLE_BACK.equals(intent.getAction())) return;
            int taskId = intent.getIntExtra(EXTRA_TASK_ID, -1);
            if (!ModuleSettings.isBackCollapseEnabled(context)) {
                blog("collapse ignored (disabled in settings) taskId=" + taskId);
                return;
            }
            blog("collapse requested taskId=" + taskId + " sender=" + sender);
            // 延迟收起：1.74 真机 finish 拦截后同帧收起，约 0.6 秒后
            // SystemUI 重启。finish 时预测性返回动画可能还没收尾
            // （back noted 到 finish 1895ms，是长按住手势后松手），
            // 立刻收起会让展开窗移除/TaskView detach 与返回动画的
            // leash/snapshot 释放相撞。延迟 450ms 等返回动画与
            // Activity 恢复稳定后再收起；同 taskId 重复请求去重。
            if (!sPendingCollapseTaskIds.add(taskId)) {
                blog("collapse deduped taskId=" + taskId);
                return;
            }
            Handler main = new Handler(Looper.getMainLooper());
            blog("collapse scheduled taskId=" + taskId
                    + " delayMs=" + COLLAPSE_DELAY_MS + " thread=main");
            main.postDelayed(() -> {
                sPendingCollapseTaskIds.remove(taskId);
                try {
                    blog("collapse executing taskId=" + taskId
                            + " mainThread="
                            + (Looper.myLooper() == Looper.getMainLooper()));
                    Object expandedView = sExpandedViewRef != null
                            ? sExpandedViewRef.get() : null;
                    boolean done = expandedView != null
                            && MoreBubbleHookModule
                                    .collapseBubbleExpandedView(expandedView);
                    if (!done) {
                        Object manager = sBubblesManagerRef != null
                                ? sBubblesManagerRef.get() : null;
                        if (manager != null) {
                            done = MoreBubbleHookModule
                                    .collapseViaBubblesManager(manager);
                        }
                    }
                    blog("collapse submitted taskId=" + taskId + " done=" + done);
                    // 存活判别：收起后 1.2 秒这行还在，说明 SystemUI
                    // 没在收起动画里死；不在则死在收起后 1.2 秒内。
                    main.postDelayed(() -> blog(
                            "collapse survived +1200ms taskId=" + taskId), 1200L);
                } catch (Throwable t) {
                    blog("collapse executing failed taskId=" + taskId
                            + " err=" + t);
                }
            }, COLLAPSE_DELAY_MS);
        }
    }

    // ==================== 反射工具（容错） ====================

    /** 反射句柄缓存：finish 路径在 WM 锁内，不重复走类层级查找。 */
    private static final Map<String, Field> sFieldCache = new ConcurrentHashMap<>();
    private static final Map<String, Method> sMethodCache = new ConcurrentHashMap<>();
    private static final Field NO_FIELD;
    private static final Method NO_METHOD;
    static {
        Field f = null;
        Method m = null;
        try { f = BackCollapseBridge.class.getDeclaredField("TAG"); } catch (Throwable ignored) {}
        try { m = BackCollapseBridge.class.getDeclaredMethod("pruneRegistry"); } catch (Throwable ignored) {}
        NO_FIELD = f;
        NO_METHOD = m;
    }

    private static Object readField(Object obj, String name) {
        if (obj == null) return null;
        String key = obj.getClass().getName() + '#' + name;
        Field field = sFieldCache.get(key);
        if (field == null) {
            Class<?> cls = obj.getClass();
            while (cls != null && field == null) {
                try {
                    field = cls.getDeclaredField(name);
                    field.setAccessible(true);
                } catch (NoSuchFieldException e) {
                    cls = cls.getSuperclass();
                } catch (Throwable t) {
                    break;
                }
            }
            if (field == null) field = NO_FIELD;
            if (field != null) sFieldCache.put(key, field);
        }
        if (field == null || field == NO_FIELD) return null;
        try {
            return field.get(obj);
        } catch (Throwable t) {
            return null;
        }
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
        String key = cls.getName() + '#' + name + '/' + params.length;
        Method cached = sMethodCache.get(key);
        if (cached != null) return cached == NO_METHOD ? null : cached;
        Method found = null;
        Class<?> c = cls;
        while (c != null && found == null) {
            try {
                found = c.getDeclaredMethod(name, params);
                found.setAccessible(true);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                break;
            }
        }
        Method toCache = found != null ? found : NO_METHOD;
        if (toCache != null) sMethodCache.put(key, toCache);
        return found;
    }
}
