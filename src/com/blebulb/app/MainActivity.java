package com.blebulb.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.NumberPicker;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.blebulb.app.ble.BleBulbManager;
import com.blebulb.app.ble.ConnectionPolicy;
import com.blebulb.app.cloud.CloudAuth;
import com.blebulb.app.cloud.XiaomiOtpLogin;
import com.blebulb.app.mesh.Fe95MiotClient;
import com.blebulb.app.mesh.GattProxyClient;
import com.blebulb.app.mesh.MeshNode;
import com.blebulb.app.mesh.MeshStack;
import com.blebulb.app.mesh.MiotMeshControl;
import com.blebulb.app.mesh.MiotMeshLogin;
import com.blebulb.app.automation.AwayMonitorService;
import com.blebulb.app.automation.AwaySettings;
import com.blebulb.app.automation.AwayTimer;
import com.blebulb.app.ui.AmbientLightBackgroundView;
import com.blebulb.app.ui.CapsuleBrightnessSliderView;
import com.blebulb.app.ui.ColorTempPadView;
import com.blebulb.app.ui.MiIconView;
import com.blebulb.app.ui.PresetCircleView;
import com.blebulb.app.ui.SceneCardView;
import com.blebulb.app.update.AppUpdater;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 米家风格 BLE Mesh 灯泡控制主界面（yeelink.light.mbulb3）：
 *  - 视觉布局严格对齐米家三页：主界面 / 情景模式（8 预设）/ 色温调节 2D 拾色板底部弹窗
 *  - 底层保持已真机验证的 FE95 miot-mesh-login + mi.miot.ble (0101/0102) AES-CCM YGLC 直连协议
 *  - 完整覆盖：开关、亮度胶囊条、2D 色温调节、我的模式（4 预设 + 编辑持久化）、
 *    定时/延时关灯（03 03）、8 情景模式、凌动™开关（03 05）、通电默认状态（03 0B）、
 *    小米账号密码/短信 OTP/扫码登录、BLE 扫描与设备切换、诊断日志。
 */
public class MainActivity extends Activity implements BleBulbManager.Listener, MeshNode.Listener {

    public static final String EXTRA_WIDGET_POWER = "widget_power";
    private static final String STATE_WIDGET_POWER = "pending_widget_power";
    private static final int REQ_PERM = 1001;
    private static final int REQ_INSTALL_PERM = 1002;
    private static final int REQ_IMPORT_LTMK = 1003;
    private static final String PREF = "blebulb_session";
    private static final long CONNECT_TIMEOUT_MS = 11700L; // 与 ConnectionPolicy.TOTAL_BUDGET_MS 对齐

    private static final int CONN_NEED_LOGIN = 0;
    private static final int CONN_BLE_OFF = 1;
    private static final int CONN_CONNECTING = 2;
    private static final int CONN_CONNECTED = 3;
    private static final int CONN_DISCONNECTED = 4;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final ExecutorService qrPool = Executors.newSingleThreadExecutor();

    // ------------------------------------------------------------------
    // 预设数据结构
    // ------------------------------------------------------------------

    private static final class ModePreset {
        int brightness; // 1..100
        int kelvin;     // 2700..6500

        ModePreset(int br, int ct) {
            this.brightness = br;
            this.kelvin = ct;
        }
    }

    private static final class ScenePreset {
        final String name;
        final int brightness; // 1..100
        final int kelvin;     // -1 表示不改色温，仅改亮度

        ScenePreset(String name, int br, int ct) {
            this.name = name;
            this.brightness = br;
            this.kelvin = ct;
        }
    }

    private static final ScenePreset[] OFFICIAL_SCENES = new ScenePreset[]{
            new ScenePreset("亮度50%", 50, -1),
            new ScenePreset("亮度25%", 25, -1),
            new ScenePreset("婴儿模式", 1, 3997),
            new ScenePreset("阅读模式", 100, 4000),
            new ScenePreset("夜间阅读", 40, 4000),
            new ScenePreset("高效工作", 100, 5000),
            new ScenePreset("家的温暖", 80, 2700),
            new ScenePreset("防蓝光", 30, 2700)
    };

    private final ModePreset[] myModes = new ModePreset[]{
            new ModePreset(25, 3600),
            new ModePreset(50, 4600),
            new ModePreset(75, 5500),
            new ModePreset(100, 6500)
    };

    // ------------------------------------------------------------------
    // 视图引用
    // ------------------------------------------------------------------

    private AmbientLightBackgroundView ambientBg;
    private View rootContainer, topBar, scenesTopBar, settingsTopBar, ctSheetPanel;
    private ScrollView cardsScroll;
    private TextView tvTitle, tvSubtitle;
    private MiIconView btnBack, btnMore, btnScenesBack, btnSettingsBack;

    // 连接卡片
    private View cardConn;
    private MiIconView ivConnIcon;
    private TextView tvConnText, btnConnAction;

    // 电源 / 亮度 / 色温 / 我的模式 / 定时 / 情景模式
    private View cardPower, cardCt, rowTimer, rowScene;
    private MiIconView ivPowerIcon, ivCtIcon, ivCtArrow, ivTimerIcon, ivTimerArrow, ivSceneIcon, ivSceneArrow, ivMiLogo;
    private TextView tvPowerLabel, tvBrLabel, tvBrVal, tvCtTitle, tvCtSub, tvModesTitle, tvTimerTitle, tvTimerSub, tvSceneTitle;
    private CapsuleBrightnessSliderView sliderBrightness;
    private final PresetCircleView[] presetViews = new PresetCircleView[4];

    // 色温调节 / 编辑我的模式底部弹窗
    private View overlayCtSheet, ctSheetScrim, sheetEditBrWrap;
    private TextView tvSheetCtTitle, tvSheetCtSub, tvSheetBrSub, btnCtCancel, btnCtConfirm;
    private CapsuleBrightnessSliderView sheetSliderBr;
    private ColorTempPadView ctPad;

    // 情景模式全屏页
    private View pageScenes;
    private LinearLayout scenesList;

    // 设置全屏页
    private View pageSettings;
    private TextView tvSetDelayVal, tvSetDefaultVal, tvSetDevice, tvSetConnState, tvSetAccount;
    private TextView tvSetVersion, tvSetUpdateBadge;
    private Switch swLingdong;
    private Switch swAutoUpdate;
    private Switch swAwayMonitor;
    private Switch swAwayMain;
    private TextView tvAwayStatus, tvAwaySummary;
    private boolean updatingSettingsUi = false;
    private boolean awayTakeoverPending = false;
    private boolean awayServiceArmed = false;
    private boolean foregroundVisible = false;
    private int awayMinutes = 3;
    private String awayTimerTarget = "";
    private AwayTimer awayTimer;
    private BroadcastReceiver awayReceiver;
    private boolean awayReceiverRegistered;

    // GitHub 自动更新状态与弹窗引用
    private AppUpdater.ReleaseInfo latestRelease;
    private boolean updateChecking = false;
    private boolean updateDownloading = false;
    private File pendingInstallPermApkFile;
    private File lastDownloadedApkFile;
    private AlertDialog updateDialog;
    private TextView updateDialogStatusView;
    private ProgressBar updateDialogProgressBar;
    private TextView updateDialogPrimaryBtn;
    private TextView updateDialogCancelBtn;
    private AtomicBoolean updateDownloadCancel;

    // 登录弹窗中的动态引用（打开弹窗时绑定，关闭时置空）
    private AlertDialog loginDialog;
    private TextView dlgLoginState;
    private View dlgOtpPanel;
    private EditText dlgEtUser, dlgEtPass, dlgEtOtp;
    private TextView dlgBtnQr;
    private ImageView dlgIvQr;

    // BLE 扫描弹窗动态引用
    private AlertDialog scanDialog;
    private DeviceAdapter scanAdapter;
    private TextView dlgScanBtn, dlgScanHint;

    // 诊断日志弹窗引用
    private TextView dlgDiagLog;

    // ------------------------------------------------------------------
    // BLE / Mesh / YGLC 状态
    // ------------------------------------------------------------------

    private BleBulbManager ble;
    private MeshNode node;
    private int meshNetKeyIv;
    private boolean meshKeysReady = false;
    private int selectedIndex = 0;
    private int selectedDst = 0;
    private String selectedModel = "";
    private String currentLtmk = "";
    private String directBleMac = "";
    private boolean localKeyMode = false;
    private String selectedCloudMac = "";

    private final List<String> cloudLabels = new ArrayList<String>();
    private final List<Integer> cloudAddrs = new ArrayList<Integer>();
    private final List<String> cloudDetails = new ArrayList<String>();
    private final List<String> cloudLtmks = new ArrayList<String>();
    private String pendingNetKey = "";
    private String pendingAppKey = "";
    private int pendingIvIndex = 0;

    private Fe95MiotClient fe95;
    private MiotMeshLogin miotLogin;
    private MiotMeshControl ctl;
    private boolean fe95Mode = false;
    private boolean specReady = false;
    private int specSessionGen = 0;
    private int f0Attempts = 0;

    private boolean miotBleReady = false;
    private int bleSessionGen = 0;
    private int connState = CONN_NEED_LOGIN;
    private boolean pendingAutoConnect = false;
    private boolean pendingScanAfterPerm = false;

    /** 连接阶梯状态机（直连 -> 定向扫描 -> 刷新重连）。 */
    private final ConnectionPolicy connPolicy = new ConnectionPolicy();
    /** 阶梯内部正在切换尝试，期间的断开回调不刷新成「已断开」UI。 */
    private boolean ladderAdvancing = false;

    private static final class BleCmd {
        final String key;
        final byte[] plain;
        final String what;

        BleCmd(String key, byte[] plain, String what) {
            this.key = key;
            this.plain = plain;
            this.what = what;
        }
    }

    private final ArrayDeque<BleCmd> bleCmdQueue = new ArrayDeque<BleCmd>();
    private boolean bleCmdCooling = false;
    private volatile boolean queuedSetOn = false;
    private volatile boolean queuedSetBr = false;
    private volatile boolean queuedSetCt = false;
    private int lastDragSentBr = -1;
    private int lastDragSentCt = -1;
    private final Map<Integer, String> pendingSets = new ConcurrentHashMap<Integer, String>();

    // 设备真实状态（由 0102 回包更新）
    private boolean isOn = false;
    private int devOn = -1;            // -1 未知, 0 关, 1 开
    private int pendingWidgetPower = -1;
    private boolean activityReady = false;
    private int devBrightness = -1;    // -1 未知, 1..100
    private int devColorTempK = -1;    // -1 未知, 2700..6500
    private int devDelayOffMin = 0;    // 0 关闭, 1..60 分钟
    private int devSmartSwitch = -1;   // -1 未知, 0 关, 1 开
    private boolean devPowerupKnown = false;
    private boolean devInitPowerOn = true;
    private boolean devSaveLastState = false;

    // UI 交互状态
    private int brightness = 80;
    private int colorTempK = 4000;
    private int selectedModeIndex = -1;
    private boolean draggingBrightness = false;
    private boolean draggingTemp = false;
    private int editingPresetIndex = -1; // -1=色温调节模式, 0..3=编辑我的模式
    private int editTempBr = 50;
    private int editTempK = 4000;
    private int preEditBr = 80;
    private int preEditK = 4000;

    // 云账号
    private final CloudAuth cloud = new CloudAuth("cn");
    private CloudAuth.Session session;
    private XiaomiOtpLogin otpLogin;
    private String otpNotificationUrl = "";
    private int otpSendCount = 0;
    private boolean loggingIn = false;
    private int loginSeq = 0;
    private long otpNextSendAt = 0L;
    private boolean otpSendInFlight = false;

    // 通信调试日志（保存在内存中，从「设置 -> 通信日志」查看，绝不输出密钥原文）
    private final StringBuilder traceBuf = new StringBuilder();

    private final Runnable connectTimeoutTask = new Runnable() {
        @Override
        public void run() {
            if (miotBleReady) return;
            if (connPolicy.isActive() && connState == CONN_CONNECTING) {
                trace("connect ladder: attempt " + connPolicy.attempt() + " timeout");
                advanceLadder("timeout");
                return;
            }
            if (connState == CONN_CONNECTING && !miotBleReady) {
                trace("BLE connect timeout");
                if (ble != null) ble.disconnect();
                resetBleSession();
                onBleDisconnectedUi();
            }
        }
    };

    private final Runnable delayPollTask = new Runnable() {
        @Override
        public void run() {
            if (bleDirectReady() && devDelayOffMin > 0) {
                enqueueBleCmd("get:3:3", ctl.buildYglcGetDelayOff(), "轮询延时关灯");
                main.postDelayed(this, 15000L);
            }
        }
    };

    private final Runnable awayTick = new Runnable() {
        @Override public void run() {
            if (awayTimer != null && AwaySettings.OWNER_ACTIVITY.equals(AwaySettings.owner(MainActivity.this))) {
                awayTimer.tick(android.os.SystemClock.elapsedRealtime());
            }
            if (activityReady && foregroundVisible) {
                updateAwaySettingsUi();
                main.postDelayed(this, 1000L);
            }
        }
    };

    private final Runnable awayTakeoverWatchdog = new Runnable() {
        @Override public void run() {
            if (!activityReady || !foregroundVisible || !awayTakeoverPending) return;
            if (AwayMonitorService.isHoldingGatt()) {
                main.postDelayed(this, 600L);
                return;
            }
            awayTakeoverPending = false;
            AwaySettings.log("[ui] takeover watchdog reclaimed ownership");
            if (AwaySettings.hasWork(MainActivity.this)) {
                AwaySettings.owner(MainActivity.this, AwaySettings.OWNER_ACTIVITY);
            } else {
                AwaySettings.owner(MainActivity.this, AwaySettings.OWNER_NONE);
            }
            if (meshKeysReady && !currentLtmk.isEmpty() && hasAllPermissions() && ble.isEnabled()
                    && !selectedDeviceMac().isEmpty()) {
                main.removeCallbacks(awayAutoReconnectTask);
                connState = CONN_DISCONNECTED;
                connectSelectedBulb();
            } else if (!bleDirectReady()) {
                connState = (!meshKeysReady || currentLtmk.isEmpty()) ? CONN_NEED_LOGIN
                        : (!ble.isEnabled() ? CONN_BLE_OFF : CONN_DISCONNECTED);
                renderMainUi(false);
                renderSettingsUi();
            }
        }
    };

    private final Runnable awayAutoReconnectTask = new Runnable() {
        @Override public void run() {
            if (!activityReady || !foregroundVisible) return;
            if (!AwaySettings.hasWork(MainActivity.this)) return;
            String owner = AwaySettings.owner(MainActivity.this);
            if (!AwaySettings.OWNER_ACTIVITY.equals(owner) && !AwaySettings.OWNER_NONE.equals(owner)) return;
            if (connState == CONN_CONNECTED || connState == CONN_CONNECTING || awayTakeoverPending) return;
            if (meshKeysReady && !currentLtmk.isEmpty() && hasAllPermissions() && ble.isEnabled()
                    && !selectedDeviceMac().isEmpty()) {
                trace("away foreground auto-reconnect");
                connectSelectedBulb();
            }
        }
    };

    private final Runnable autoUpdateCheckTask = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing() && !isDestroyed() && AppUpdater.isAutoCheckEnabled(MainActivity.this)) {
                checkForUpdates(false);
            }
        }
    };

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            pendingWidgetPower = savedInstanceState.getInt(STATE_WIDGET_POWER, -1);
        }
        captureWidgetPower(getIntent());
        setupImmersiveWindow();
        setContentView(R.layout.activity_main);

        otpLogin = new XiaomiOtpLogin();
        String savedOtpDeviceId = prefs().getString("otpDeviceId", "");
        if (savedOtpDeviceId.isEmpty()) {
            savedOtpDeviceId = XiaomiOtpLogin.createDeviceId();
            prefs().edit().putString("otpDeviceId", savedOtpDeviceId).apply();
        }
        otpLogin.setDeviceId(savedOtpDeviceId);
        otpLogin.setLog(new XiaomiOtpLogin.LogSink() {
            @Override
            public void log(String s) {
                trace(s);
            }
        });
        CloudAuth.logHook = new CloudAuth.LogSink() {
            @Override
            public void log(String s) {
                trace(s);
            }
        };

        ble = new BleBulbManager(this, this);
        node = new MeshNode(this);
        node.setUnicastAddress(0x7FFF);
        setupMeshBridge();

        bindViews();
        applyStatusBarInsets();
        loadMyModes();
        buildSceneCards();
        boolean restored = loadState();
        if (restored) {
            trace("restored saved session, devices=" + cloudLabels.size());
        }
        awayMinutes = AwaySettings.minutes(this);
        awayTimerTarget = AwaySettings.mac(this);
        awayTimer = new AwayTimer(new AwayTimer.Driver() {
            @Override public boolean queue(boolean power, int value, String tag) {
                return enqueueAwayTimerCommand(power, value, tag);
            }
            @Override public void discard(String tag) { discardAwayTimerCommand(tag); }
            @Override public void status(String message) {
                AwaySettings.status(MainActivity.this, message);
                renderSettingsUi();
            }
            @Override public void confirmed(int minutes) {
                AwaySettings.confirmed(MainActivity.this);
                if (minutes == 0 && AwaySettings.cancelling(MainActivity.this)) {
                    AwaySettings.markCancelled(MainActivity.this);
                    AwaySettings.cancelled(MainActivity.this);
                    AwaySettings.owner(MainActivity.this, AwaySettings.OWNER_NONE);
                    awayTakeoverPending = false;
                    awayServiceArmed = false;
                    main.removeCallbacks(awayTakeoverWatchdog);
                    main.removeCallbacks(awayAutoReconnectTask);
                    stopAwayService();
                    updateAwaySettingsUi();
                    renderSettingsUi();
                    return;
                } else {
                    AwaySettings.status(MainActivity.this, minutes > 0
                            ? "已回读确认灯泡倒计时；后台续期仍可能受省电影响"
                            : "已确认灯泡倒计时关闭；等待下次开灯");
                }
                renderSettingsUi();
            }
            @Override public void reconnect() {
                if (!activityReady || !foregroundVisible
                        || !AwaySettings.OWNER_ACTIVITY.equals(AwaySettings.owner(MainActivity.this))) return;
                if (ble != null) ble.disconnect();
                resetBleSession();
                connState = CONN_DISCONNECTED;
                renderMainUi(false);
                main.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (activityReady && foregroundVisible
                                && AwaySettings.OWNER_ACTIVITY.equals(AwaySettings.owner(MainActivity.this))) {
                            connectSelectedBulb();
                        }
                    }
                }, 500L);
            }
        });

        if (!ble.isSupported()) {
            Toast.makeText(this, R.string.ble_unavailable, Toast.LENGTH_LONG).show();
        }

        if (!meshKeysReady || currentLtmk.isEmpty()) {
            connState = CONN_NEED_LOGIN;
            renderMainUi(false);
            renderSettingsUi();
        } else if (!ble.isEnabled()) {
            connState = CONN_BLE_OFF;
            renderMainUi(false);
            renderSettingsUi();
        } else if (!hasAllPermissions()) {
            connState = CONN_DISCONNECTED;
            pendingAutoConnect = true;
            renderMainUi(false);
            renderSettingsUi();
            requestPermissions();
        } else {
            connState = CONN_DISCONNECTED;
            renderMainUi(false);
            renderSettingsUi();
        }

        if (AppUpdater.isAutoCheckEnabled(this)) {
            main.postDelayed(autoUpdateCheckTask, 2200L);
        }
        activityReady = true;
        registerAwayReceiver();
        updateAwaySettingsUi();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        captureWidgetPower(intent);
        if (activityReady) {
            if (pendingWidgetPower >= 0 && !hasAllPermissions()) {
                pendingAutoConnect = true;
                requestPermissions();
            } else if (pendingWidgetPower >= 0 && bleDirectReady()) dispatchWidgetPower();
            else if (pendingWidgetPower >= 0 && connState != CONN_CONNECTING) connectSelectedBulb();
        }
    }

    private void captureWidgetPower(Intent intent) {
        if (intent != null && intent.hasExtra(EXTRA_WIDGET_POWER)) {
            int power = intent.getIntExtra(EXTRA_WIDGET_POWER, -1);
            intent.removeExtra(EXTRA_WIDGET_POWER);
            if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
            if (power == 0 || power == 1) pendingWidgetPower = power;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt(STATE_WIDGET_POWER, pendingWidgetPower);
        super.onSaveInstanceState(outState);
    }

    private void dispatchWidgetPower() {
        if (pendingWidgetPower < 0 || !bleDirectReady()) return;
        final boolean turnOn = pendingWidgetPower == 1;
        pendingWidgetPower = -1;
        trace("home widget power=" + (turnOn ? "on" : "off"));
        sendPowerCommand(turnOn);
        Toast.makeText(this, turnOn ? "桌面组件：开灯" : "桌面组件：关灯", Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        foregroundVisible = true;
        main.removeCallbacks(awayTick);
        main.post(awayTick);
        reconcileAwayOnForeground(true);
        if (pendingWidgetPower >= 0 && meshKeysReady && !currentLtmk.isEmpty()
                && hasAllPermissions() && ble.isEnabled()) {
            if (bleDirectReady()) dispatchWidgetPower();
            else if (connState != CONN_CONNECTING && !awayTakeoverPending) connectSelectedBulb();
        }
        if (pendingInstallPermApkFile != null && AppUpdater.canRequestPackageInstalls(this)) {
            File apk = pendingInstallPermApkFile;
            pendingInstallPermApkFile = null;
            triggerApkInstall(apk);
        }
    }

    @Override
    protected void onStop() {
        foregroundVisible = false;
        main.removeCallbacks(awayTakeoverWatchdog);
        main.removeCallbacks(awayAutoReconnectTask);
        if (AwaySettings.hasWork(this)) {
            main.removeCallbacks(awayTick);
            awayTakeoverPending = false;
            int seq = AwaySettings.nextHandoffSeq(this);
            AwaySettings.owner(this, AwaySettings.OWNER_PENDING);
            if (ble != null) ble.disconnect();
            resetBleSession();
            connState = CONN_DISCONNECTED;
            if (!startAwayService(AwayMonitorService.ACTION_BACKGROUND, seq)) {
                AwaySettings.owner(this, AwaySettings.OWNER_ACTIVITY);
                AwaySettings.status(this, "后台服务未能启动；离开前台期间无法续期");
            }
        }
        super.onStop();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_LTMK) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                importLocalLtmk(data.getData());
            }
            return;
        }
        if (requestCode == REQ_INSTALL_PERM && pendingInstallPermApkFile != null) {
            if (AppUpdater.canRequestPackageInstalls(this)) {
                File apk = pendingInstallPermApkFile;
                pendingInstallPermApkFile = null;
                triggerApkInstall(apk);
            } else {
                pendingInstallPermApkFile = null;
                if (updateDialogStatusView != null) {
                    updateDialogStatusView.setVisibility(View.VISIBLE);
                    updateDialogStatusView.setText("未开启“安装未知应用”权限，请授权后点击重试安装");
                }
                Toast.makeText(this, "请允许“灯泡”安装未知应用后再继续更新", Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (requestCode == AppUpdater.REQUEST_INSTALLER && updateDialogStatusView != null) {
            updateDialogStatusView.setText(resultCode == RESULT_OK
                    ? "安装已完成。"
                    : "安装未完成或已取消；可点“安装更新”重试。");
        }
    }

    @Override
    protected void onDestroy() {
        activityReady = false;
        foregroundVisible = false;
        miotLogin = null;
        main.removeCallbacks(connectTimeoutTask);
        main.removeCallbacks(delayPollTask);
        main.removeCallbacks(awayTick);
        main.removeCallbacks(awayTakeoverWatchdog);
        main.removeCallbacks(awayAutoReconnectTask);
        main.removeCallbacks(autoUpdateCheckTask);
        if (updateDownloadCancel != null) {
            updateDownloadCancel.set(true);
        }
        if (ble != null) {
            ble.stopScan();
            ble.disconnect();
        }
        if (node != null) node.close();
        unregisterAwayReceiver();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (overlayCtSheet.getVisibility() == View.VISIBLE) {
            closeColorTempSheet(editingPresetIndex >= 0);
            return;
        }
        if (pageScenes.getVisibility() == View.VISIBLE) {
            pageScenes.setVisibility(View.GONE);
            updateStatusBarAppearance();
            return;
        }
        if (pageSettings.getVisibility() == View.VISIBLE) {
            pageSettings.setVisibility(View.GONE);
            updateStatusBarAppearance();
            return;
        }
        super.onBackPressed();
    }

    private void setupImmersiveWindow() {
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(0xFF000000);
        w.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        );
    }

    private void updateStatusBarAppearance() {
        boolean overlayDark = (pageScenes != null && pageScenes.getVisibility() == View.VISIBLE)
                || (pageSettings != null && pageSettings.getVisibility() == View.VISIBLE);
        boolean lightBg = !overlayDark && (connState != CONN_CONNECTED || devOn < 0);
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
        if (lightBg && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    private void applyStatusBarInsets() {
        int sbH = dp(28);
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) {
            int px = getResources().getDimensionPixelSize(resId);
            if (px > 0) sbH = px;
        }
        applyTopBottomInsets(sbH, 0);
        if (rootContainer != null) {
            rootContainer.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int top = insets.getSystemWindowInsetTop();
                    int bottom = insets.getSystemWindowInsetBottom();
                    if (top > 0) {
                        applyTopBottomInsets(top, bottom);
                    }
                    return insets;
                }
            });
            rootContainer.requestApplyInsets();
        }
    }

    private void applyTopBottomInsets(int statusTop, int navBottom) {
        if (topBar != null) {
            topBar.setPadding(0, statusTop, 0, 0);
        }
        if (scenesTopBar != null) {
            scenesTopBar.setPadding(0, statusTop, 0, 0);
        }
        if (settingsTopBar != null) {
            settingsTopBar.setPadding(0, statusTop, 0, 0);
        }
        if (ctSheetPanel != null) {
            ctSheetPanel.setPadding(dp(24), dp(24), dp(24), dp(26) + navBottom);
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void trace(String line) {
        android.util.Log.d("BleBulbMesh", line);
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (traceBuf) {
            traceBuf.append(ts).append(' ').append(line).append('\n');
            if (traceBuf.length() > 6000) {
                traceBuf.delete(0, traceBuf.length() - 6000);
            }
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (dlgDiagLog != null) {
                    synchronized (traceBuf) {
                        dlgDiagLog.setText(traceBuf.toString());
                    }
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // 视图绑定与交互
    // ------------------------------------------------------------------

    private void bindViews() {
        rootContainer = findViewById(R.id.root_container);
        ambientBg = findViewById(R.id.ambient_bg);
        topBar = findViewById(R.id.top_bar);
        scenesTopBar = findViewById(R.id.scenes_top_bar);
        settingsTopBar = findViewById(R.id.settings_top_bar);
        ctSheetPanel = findViewById(R.id.ct_sheet_panel);
        cardsScroll = findViewById(R.id.cards_scroll);
        tvTitle = findViewById(R.id.tv_title);
        tvSubtitle = findViewById(R.id.tv_subtitle);

        btnBack = findViewById(R.id.btn_back);
        btnMore = findViewById(R.id.btn_more);
        btnScenesBack = findViewById(R.id.btn_scenes_back);
        btnSettingsBack = findViewById(R.id.btn_settings_back);

        btnBack.setIcon(MiIconView.TYPE_BACK, 0, 0xFFFFFFFF);
        btnMore.setIcon(MiIconView.TYPE_MORE, 0, 0xFFFFFFFF);
        btnScenesBack.setIcon(MiIconView.TYPE_BACK, 0, 0xFFFFFFFF);
        btnSettingsBack.setIcon(MiIconView.TYPE_BACK, 0, 0xFFFFFFFF);

        cardConn = findViewById(R.id.card_conn);
        ivConnIcon = findViewById(R.id.iv_conn_icon);
        tvConnText = findViewById(R.id.tv_conn_text);
        btnConnAction = findViewById(R.id.btn_conn_action);

        cardPower = findViewById(R.id.card_power);
        ivPowerIcon = findViewById(R.id.iv_power_icon);
        tvPowerLabel = findViewById(R.id.tv_power_label);

        tvBrLabel = findViewById(R.id.tv_br_label);
        tvBrVal = findViewById(R.id.tv_br_val);
        sliderBrightness = findViewById(R.id.slider_brightness);

        cardCt = findViewById(R.id.card_ct);
        ivCtIcon = findViewById(R.id.iv_ct_icon);
        tvCtTitle = findViewById(R.id.tv_ct_title);
        tvCtSub = findViewById(R.id.tv_ct_sub);
        ivCtArrow = findViewById(R.id.iv_ct_arrow);

        tvModesTitle = findViewById(R.id.tv_modes_title);
        presetViews[0] = findViewById(R.id.preset_0);
        presetViews[1] = findViewById(R.id.preset_1);
        presetViews[2] = findViewById(R.id.preset_2);
        presetViews[3] = findViewById(R.id.preset_3);

        rowTimer = findViewById(R.id.row_timer);
        ivTimerIcon = findViewById(R.id.iv_timer_icon);
        tvTimerTitle = findViewById(R.id.tv_timer_title);
        tvTimerSub = findViewById(R.id.tv_timer_sub);
        ivTimerArrow = findViewById(R.id.iv_timer_arrow);

        rowScene = findViewById(R.id.row_scene);
        ivSceneIcon = findViewById(R.id.iv_scene_icon);
        tvSceneTitle = findViewById(R.id.tv_scene_title);
        ivSceneArrow = findViewById(R.id.iv_scene_arrow);

        ivMiLogo = findViewById(R.id.iv_mi_logo);
        ivMiLogo.setIcon(MiIconView.TYPE_MI_LOGO, 0, 0xFFFFFFFF);

        ivCtArrow.setIcon(MiIconView.TYPE_CHEVRON, 0, 0xFF666666);
        ivTimerArrow.setIcon(MiIconView.TYPE_CHEVRON, 0, 0xFF666666);
        ivSceneArrow.setIcon(MiIconView.TYPE_CHEVRON, 0, 0xFF666666);

        // 色温弹窗
        overlayCtSheet = findViewById(R.id.overlay_ct_sheet);
        ctSheetScrim = findViewById(R.id.ct_sheet_scrim);
        sheetEditBrWrap = findViewById(R.id.sheet_edit_br_wrap);
        tvSheetCtTitle = findViewById(R.id.tv_sheet_ct_title);
        tvSheetCtSub = findViewById(R.id.tv_sheet_ct_sub);
        tvSheetBrSub = findViewById(R.id.tv_sheet_br_sub);
        sheetSliderBr = findViewById(R.id.sheet_slider_br);
        ctPad = findViewById(R.id.ct_pad);
        btnCtCancel = findViewById(R.id.btn_ct_cancel);
        btnCtConfirm = findViewById(R.id.btn_ct_confirm);

        // 情景模式页
        pageScenes = findViewById(R.id.page_scenes);
        scenesList = findViewById(R.id.scenes_list);

        // 设置页
        pageSettings = findViewById(R.id.page_settings);
        tvSetDelayVal = findViewById(R.id.tv_set_delay_val);
        tvSetDefaultVal = findViewById(R.id.tv_set_default_val);
        tvSetDevice = findViewById(R.id.tv_set_device);
        tvSetConnState = findViewById(R.id.tv_set_conn_state);
        tvSetAccount = findViewById(R.id.tv_set_account);
        tvSetVersion = findViewById(R.id.tv_set_version);
        tvSetUpdateBadge = findViewById(R.id.tv_set_update_badge);
        swLingdong = findViewById(R.id.sw_lingdong);
        swAutoUpdate = findViewById(R.id.sw_auto_update);
        swAwayMonitor = findViewById(R.id.sw_away_monitor);
        swAwayMain = findViewById(R.id.sw_away_main);
        tvAwayStatus = findViewById(R.id.tv_away_status);
        tvAwaySummary = findViewById(R.id.tv_away_summary);

        setChevronIcon(R.id.iv_set_delay_arrow);
        setChevronIcon(R.id.iv_set_default_arrow);
        setChevronIcon(R.id.iv_set_device_arrow);
        setChevronIcon(R.id.iv_set_reconnect_arrow);
        setChevronIcon(R.id.iv_set_scan_arrow);
        setChevronIcon(R.id.iv_set_account_arrow);
        setChevronIcon(R.id.iv_set_refresh_arrow);
        setChevronIcon(R.id.iv_set_diag_arrow);
        setChevronIcon(R.id.iv_set_update_arrow);
        setChevronIcon(R.id.iv_set_github_arrow);

        // 导航栏事件
        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onBackPressed();
            }
        });
        btnMore.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (overlayCtSheet.getVisibility() == View.VISIBLE) {
                    closeColorTempSheet(false);
                }
                renderSettingsUi();
                pageSettings.setVisibility(View.VISIBLE);
                updateStatusBarAppearance();
                if (bleDirectReady()) {
                    enqueueBleCmd("get:3:3", ctl.buildYglcGetDelayOff(), "读取延时关灯");
                    enqueueBleCmd("get:3:5", ctl.buildYglcGetSmartSwitch(), "读取凌动开关");
                    enqueueBleCmd("get:3:11", ctl.buildYglcGetPowerup(), "读取默认状态");
                }
            }
        });
        btnScenesBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pageScenes.setVisibility(View.GONE);
                updateStatusBarAppearance();
            }
        });
        btnSettingsBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pageSettings.setVisibility(View.GONE);
                updateStatusBarAppearance();
            }
        });

        // 连接卡片点击
        View.OnClickListener connClick = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (connState == CONN_NEED_LOGIN) {
                    showLoginDialog();
                } else if (connState == CONN_CONNECTED && bleDirectReady()) {
                    Toast.makeText(MainActivity.this, "正在刷新灯泡状态…", Toast.LENGTH_SHORT).show();
                    requestAllYglcState();
                } else {
                    connectSelectedBulb();
                }
            }
        };
        cardConn.setOnClickListener(connClick);
        btnConnAction.setOnClickListener(connClick);

        // 电源开关卡片
        cardPower.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!ensureConnectedOrHint()) return;
                boolean targetOn = !isOn;
                sendPowerCommand(targetOn);
            }
        });

        // 胶囊亮度条
        sliderBrightness.setListener(new CapsuleBrightnessSliderView.OnSliderListener() {
            @Override
            public void onStartTracking() {
                draggingBrightness = true;
                lastDragSentBr = -1;
            }

            @Override
            public void onProgressChanged(int percent, boolean fromUser) {
                if (!fromUser) return;
                brightness = percent;
                devBrightness = percent;
                selectedModeIndex = -1;
                tvBrVal.setText(percent + "%");
                if (devOn == 1 || isOn) {
                    ambientBg.setLightState(AmbientLightBackgroundView.MODE_ON, brightness, colorTempK, false);
                }
                if (bleDirectReady()) {
                    if (!isOn) {
                        isOn = true;
                        devOn = 1;
                        enqueueBleCmd("set:2:1", ctl.buildYglcSetOn(true), "开灯");
                    }
                    lastDragSentBr = percent;
                    enqueueBleCmd("set:2:2", ctl.buildYglcSetBrightness(percent), "亮度=" + percent + "%");
                }
            }

            @Override
            public void onStopTracking(int percent) {
                draggingBrightness = false;
                brightness = percent;
                devBrightness = percent;
                selectedModeIndex = -1;
                if (!ensureConnectedOrHint()) {
                    renderMainUi(false);
                    return;
                }
                if (!isOn) {
                    sendPowerCommand(true);
                }
                if (!bleDirectReady() || percent != lastDragSentBr) {
                    sendBrightnessCommand(percent);
                }
                lastDragSentBr = -1;
                renderMainUi(true);
            }
        });

        // 色温调节卡片 -> 打开截图 3 底部弹窗
        cardCt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openColorTempSheet(-1);
            }
        });

        // 我的模式 4 个预设圆点
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            presetViews[i].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (selectedModeIndex == idx && isOn) {
                        // 与官方 ConfigMode 一致：再次点击已选圆点进入编辑
                        openColorTempSheet(idx);
                    } else {
                        applyMyMode(idx);
                    }
                }
            });
            presetViews[i].setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    openColorTempSheet(idx);
                    return true;
                }
            });
        }

        // 定时（延时关灯）
        rowTimer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDelayOffDialog();
            }
        });

        // 情景模式 -> 打开截图 2 全屏页
        rowScene.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pageScenes.setVisibility(View.VISIBLE);
                updateStatusBarAppearance();
            }
        });

        // 色温弹窗事件
        ctSheetScrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeColorTempSheet(editingPresetIndex >= 0);
            }
        });
        btnCtCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeColorTempSheet(true);
            }
        });
        btnCtConfirm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (editingPresetIndex >= 0 && editingPresetIndex < 4) {
                    myModes[editingPresetIndex].brightness = editTempBr;
                    myModes[editingPresetIndex].kelvin = editTempK;
                    saveMyModes();
                    selectedModeIndex = editingPresetIndex;
                    brightness = editTempBr;
                    colorTempK = editTempK;
                    devBrightness = editTempBr;
                    devColorTempK = editTempK;
                    Toast.makeText(MainActivity.this, "已保存预设 #" + (editingPresetIndex + 1), Toast.LENGTH_SHORT).show();
                }
                closeColorTempSheet(false);
            }
        });

        ctPad.setListener(new ColorTempPadView.OnColorTempListener() {
            @Override
            public void onColorTempChanging(int kelvin) {
                draggingTemp = true;
                tvSheetCtSub.setText(getString(R.string.color_temp_sub, kelvin));
                if (editingPresetIndex >= 0) {
                    editTempK = kelvin;
                } else {
                    colorTempK = kelvin;
                    devColorTempK = kelvin;
                    selectedModeIndex = -1;
                }
                ambientBg.setLightState(
                        AmbientLightBackgroundView.MODE_ON,
                        editingPresetIndex >= 0 ? editTempBr : brightness,
                        kelvin,
                        false
                );
                if (bleDirectReady()) {
                    if (!isOn) {
                        isOn = true;
                        devOn = 1;
                        enqueueBleCmd("set:2:1", ctl.buildYglcSetOn(true), "开灯");
                    }
                    lastDragSentCt = kelvin;
                    enqueueBleCmd("set:2:3", ctl.buildYglcSetColorTemp(kelvin), "色温=" + kelvin + "K");
                }
            }

            @Override
            public void onColorTempChanged(int kelvin) {
                draggingTemp = false;
                tvSheetCtSub.setText(getString(R.string.color_temp_sub, kelvin));
                if (editingPresetIndex >= 0) {
                    editTempK = kelvin;
                } else {
                    colorTempK = kelvin;
                    devColorTempK = kelvin;
                    selectedModeIndex = -1;
                }
                if (bleDirectReady() || cloudReady()) {
                    if (!isOn) sendPowerCommand(true);
                    if (!bleDirectReady() || kelvin != lastDragSentCt) {
                        sendColorTempCommand(kelvin);
                    }
                }
                lastDragSentCt = -1;
                renderMainUi(false);
            }
        });

        sheetSliderBr.setListener(new CapsuleBrightnessSliderView.OnSliderListener() {
            @Override
            public void onStartTracking() {
                draggingBrightness = true;
                lastDragSentBr = -1;
            }

            @Override
            public void onProgressChanged(int percent, boolean fromUser) {
                if (!fromUser) return;
                editTempBr = percent;
                tvSheetBrSub.setText("亮度 " + percent + "%");
                ambientBg.setLightState(AmbientLightBackgroundView.MODE_ON, editTempBr, editTempK, false);
                if (bleDirectReady()) {
                    if (!isOn) {
                        isOn = true;
                        devOn = 1;
                        enqueueBleCmd("set:2:1", ctl.buildYglcSetOn(true), "开灯");
                    }
                    lastDragSentBr = percent;
                    enqueueBleCmd("set:2:2", ctl.buildYglcSetBrightness(percent), "编辑预设亮度=" + percent + "%");
                }
            }

            @Override
            public void onStopTracking(int percent) {
                draggingBrightness = false;
                editTempBr = percent;
                tvSheetBrSub.setText("亮度 " + percent + "%");
                if (bleDirectReady() || cloudReady()) {
                    if (!isOn) sendPowerCommand(true);
                    if (!bleDirectReady() || percent != lastDragSentBr) {
                        sendBrightnessCommand(percent);
                    }
                }
                lastDragSentBr = -1;
            }
        });

        // 设置页各行事件
        findViewById(R.id.set_row_delay).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDelayOffDialog();
            }
        });
        findViewById(R.id.set_row_away_monitor).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onAwayRowClicked(); }
        });
        CompoundButton.OnCheckedChangeListener awayListener = new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton button, boolean checked) {
                if (updatingSettingsUi) return;
                if (AwaySettings.cancelling(MainActivity.this)) {
                    updateAwaySettingsUi();
                    showAwayCancelPendingDialog();
                    return;
                }
                if (checked) showAwayMonitorDialog();
                else disableAwayMonitor();
            }
        };
        swAwayMonitor.setOnCheckedChangeListener(awayListener);
        swAwayMain.setOnCheckedChangeListener(awayListener);
        findViewById(R.id.row_away).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                onAwayRowClicked();
            }
        });
        swLingdong.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingSettingsUi) return;
                if (!bleDirectReady()) {
                    updatingSettingsUi = true;
                    swLingdong.setChecked(!isChecked);
                    updatingSettingsUi = false;
                    Toast.makeText(MainActivity.this, "请先蓝牙直连灯泡后再修改凌动™开关", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (isChecked) {
                    new AlertDialog.Builder(MainActivity.this, android.R.style.Theme_Material_Dialog_Alert)
                            .setTitle("开启凌动™开关")
                            .setMessage("请确保已购买并安装小米米家墙壁开关或 Yeelight 凌动开关，且已设为自回弹模式，否则可能引起控制异常。")
                            .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    updatingSettingsUi = true;
                                    swLingdong.setChecked(false);
                                    updatingSettingsUi = false;
                                }
                            })
                            .setPositiveButton("确定开启", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    devSmartSwitch = 1;
                                    enqueueBleCmd("set:3:5", ctl.buildYglcSetSmartSwitch(true), "开启凌动开关");
                                    enqueueBleCmd("get:3:5", ctl.buildYglcGetSmartSwitch(), "回读凌动开关");
                                }
                            })
                            .setOnCancelListener(new DialogInterface.OnCancelListener() {
                                @Override
                                public void onCancel(DialogInterface dialog) {
                                    updatingSettingsUi = true;
                                    swLingdong.setChecked(false);
                                    updatingSettingsUi = false;
                                }
                            })
                            .show();
                } else {
                    devSmartSwitch = 0;
                    enqueueBleCmd("set:3:5", ctl.buildYglcSetSmartSwitch(false), "关闭凌动开关");
                    enqueueBleCmd("get:3:5", ctl.buildYglcGetSmartSwitch(), "回读凌动开关");
                }
            }
        });
        findViewById(R.id.set_row_default_state).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDefaultStateDialog();
            }
        });
        findViewById(R.id.set_row_device).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDevicePickerDialog();
            }
        });
        findViewById(R.id.set_row_reconnect).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pageSettings.setVisibility(View.GONE);
                connectSelectedBulb();
            }
        });
        findViewById(R.id.set_row_scan).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showBleScanDialog();
            }
        });
        findViewById(R.id.set_row_account).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLoginDialog();
            }
        });
        findViewById(R.id.set_row_refresh_cloud).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (session == null) {
                    Toast.makeText(MainActivity.this, "尚未登录小米账号", Toast.LENGTH_SHORT).show();
                    showLoginDialog();
                    return;
                }
                Toast.makeText(MainActivity.this, "正在拉取云端设备与密钥…", Toast.LENGTH_SHORT).show();
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        loadMeshKeysAndDevices(session);
                    }
                });
            }
        });
        findViewById(R.id.set_row_diag).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDiagnosticsDialog();
            }
        });
        findViewById(R.id.set_row_check_update).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                checkForUpdates(true);
            }
        });
        swAutoUpdate.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingSettingsUi) return;
                AppUpdater.setAutoCheckEnabled(MainActivity.this, isChecked);
                trace("auto update check set to " + isChecked);
                Toast.makeText(MainActivity.this,
                        isChecked ? "已开启启动自动检查更新" : "已关闭启动自动检查更新",
                        Toast.LENGTH_SHORT).show();
            }
        });
        findViewById(R.id.set_row_github).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openUrlInBrowser(AppUpdater.REPO_URL);
            }
        });
    }

    private void setChevronIcon(int id) {
        MiIconView v = findViewById(id);
        if (v != null) v.setIcon(MiIconView.TYPE_CHEVRON, 0, 0xFF666666);
    }

    // ------------------------------------------------------------------
    // 情景模式页构建（严格对齐截图 2：8 张橙金渐变卡片 + 暗度遮罩 + 立即使用胶囊）
    // ------------------------------------------------------------------

    private void buildSceneCards() {
        scenesList.removeAllViews();
        for (int i = 0; i < OFFICIAL_SCENES.length; i++) {
            final ScenePreset sp = OFFICIAL_SCENES[i];

            SceneCardView card = new SceneCardView(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setSceneBrightness(sp.brightness);
            card.setPadding(dp(22), dp(14), dp(18), dp(14));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(86));
            lp.bottomMargin = dp(12);
            card.setLayoutParams(lp);

            TextView tvName = new TextView(this);
            tvName.setText(sp.name);
            tvName.setTextColor(0xFFFFFFFF);
            tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            card.addView(tvName, nameLp);

            TextView btnUse = new TextView(this);
            btnUse.setText(R.string.use_now);
            btnUse.setTextColor(0xFFFFFFFF);
            btnUse.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnUse.setGravity(Gravity.CENTER);
            btnUse.setBackgroundResource(R.drawable.bg_scene_use_btn);
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(dp(92), dp(38));
            card.addView(btnUse, btnLp);

            View.OnClickListener applyListener = new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyScenePreset(sp);
                }
            };
            card.setOnClickListener(applyListener);
            btnUse.setOnClickListener(applyListener);

            scenesList.addView(card);
        }
    }

    private void applyScenePreset(ScenePreset sp) {
        if (!ensureConnectedOrHint()) return;
        selectedModeIndex = -1;
        boolean needTurnOn = (devOn != 1);
        isOn = true;
        devOn = 1;
        brightness = sp.brightness;
        devBrightness = sp.brightness;
        if (sp.kelvin > 0) {
            colorTempK = sp.kelvin;
            devColorTempK = sp.kelvin;
        }
        if (bleDirectReady()) {
            if (needTurnOn) {
                enqueueBleCmd("set:2:1", ctl.buildYglcSetOn(true), "情景开灯:" + sp.name);
            }
            if (sp.kelvin > 0) {
                enqueueBleCmd("set:2:3", ctl.buildYglcSetColorTemp(sp.kelvin), "情景色温:" + sp.name);
            }
            enqueueBleCmd("set:2:2", ctl.buildYglcSetBrightness(sp.brightness), "情景亮度:" + sp.name);
        } else if (cloudReady()) {
            if (needTurnOn) cloudSetProp(2, 1, Boolean.TRUE, "情景开灯");
            if (sp.kelvin > 0) cloudSetProp(2, 3, sp.kelvin, "情景色温");
            cloudSetProp(2, 2, Math.max(1, (sp.brightness * 65535 + 99) / 100), "情景亮度");
        }
        renderMainUi(true);
        Toast.makeText(this, "已应用：" + sp.name, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------
    // 我的模式（4 预设 + 编辑持久化）
    // ------------------------------------------------------------------

    private void loadMyModes() {
        try {
            String raw = prefs().getString("myModesJson", "");
            if (raw == null || raw.isEmpty()) return;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < 4 && i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    int br = Math.max(1, Math.min(100, o.optInt("br", myModes[i].brightness)));
                    int ct = Math.max(2700, Math.min(6500, o.optInt("ct", myModes[i].kelvin)));
                    myModes[i].brightness = br;
                    myModes[i].kelvin = ct;
                }
            }
        } catch (Exception ignore) {
        }
    }

    private void saveMyModes() {
        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < 4; i++) {
                JSONObject o = new JSONObject();
                o.put("br", myModes[i].brightness);
                o.put("ct", myModes[i].kelvin);
                arr.put(o);
            }
            prefs().edit().putString("myModesJson", arr.toString()).apply();
        } catch (Exception ignore) {
        }
    }

    private void applyMyMode(int idx) {
        if (idx < 0 || idx >= 4) return;
        if (!ensureConnectedOrHint()) return;
        ModePreset p = myModes[idx];
        selectedModeIndex = idx;
        boolean needTurnOn = (devOn != 1);
        isOn = true;
        devOn = 1;
        brightness = p.brightness;
        devBrightness = p.brightness;
        colorTempK = p.kelvin;
        devColorTempK = p.kelvin;
        if (bleDirectReady()) {
            if (needTurnOn) {
                enqueueBleCmd("set:2:1", ctl.buildYglcSetOn(true), "模式开灯#" + (idx + 1));
            }
            enqueueBleCmd("set:2:3", ctl.buildYglcSetColorTemp(p.kelvin), "模式色温#" + (idx + 1) + "=" + p.kelvin + "K");
            enqueueBleCmd("set:2:2", ctl.buildYglcSetBrightness(p.brightness), "模式亮度#" + (idx + 1) + "=" + p.brightness + "%");
        } else if (cloudReady()) {
            if (needTurnOn) cloudSetProp(2, 1, Boolean.TRUE, "模式开灯");
            cloudSetProp(2, 3, p.kelvin, "模式色温");
            cloudSetProp(2, 2, Math.max(1, (p.brightness * 65535 + 99) / 100), "模式亮度");
        }
        renderMainUi(true);
    }

    // ------------------------------------------------------------------
    // 色温调节 / 编辑我的模式 底部弹窗（对齐截图 3）
    // ------------------------------------------------------------------

    private void openColorTempSheet(int presetIdx) {
        editingPresetIndex = presetIdx;
        preEditBr = brightness;
        preEditK = colorTempK;

        if (presetIdx >= 0 && presetIdx < 4) {
            editTempBr = myModes[presetIdx].brightness;
            editTempK = myModes[presetIdx].kelvin;
            tvSheetCtTitle.setText(R.string.edit_my_mode);
            tvSheetCtSub.setText(getString(R.string.color_temp_sub, editTempK));
            tvSheetBrSub.setText("亮度 " + editTempBr + "%");
            sheetEditBrWrap.setVisibility(View.VISIBLE);
            sheetSliderBr.setActiveOn(true);
            sheetSliderBr.setProgress(editTempBr);
            btnCtCancel.setVisibility(View.VISIBLE);
            ctPad.setKelvin(editTempK);
            ambientBg.setLightState(AmbientLightBackgroundView.MODE_ON, editTempBr, editTempK, true);
        } else {
            int initK = (devColorTempK >= 2700 && devColorTempK <= 6500) ? devColorTempK : colorTempK;
            colorTempK = initK;
            tvSheetCtTitle.setText(R.string.color_temp_title);
            tvSheetCtSub.setText(getString(R.string.color_temp_sub, initK));
            sheetEditBrWrap.setVisibility(View.GONE);
            btnCtCancel.setVisibility(View.GONE);
            ctPad.setKelvin(initK);
            ambientBg.setLightState(AmbientLightBackgroundView.MODE_ON, brightness, initK, true);
        }

        // 与官方 onSetStart="requestGlobalHide" 一致：隐藏主卡片，仅留上方环境光与顶栏（截图 3）
        cardsScroll.setVisibility(View.INVISIBLE);
        overlayCtSheet.setVisibility(View.VISIBLE);
    }

    private void closeColorTempSheet(boolean revertEdit) {
        if (revertEdit && editingPresetIndex >= 0) {
            brightness = preEditBr;
            colorTempK = preEditK;
            devBrightness = preEditBr;
            devColorTempK = preEditK;
            if (bleDirectReady() && isOn) {
                enqueueBleCmd("set:2:3", ctl.buildYglcSetColorTemp(preEditK), "恢复色温=" + preEditK + "K");
                enqueueBleCmd("set:2:2", ctl.buildYglcSetBrightness(preEditBr), "恢复亮度=" + preEditBr + "%");
            }
        }
        editingPresetIndex = -1;
        draggingTemp = false;
        draggingBrightness = false;
        overlayCtSheet.setVisibility(View.GONE);
        cardsScroll.setVisibility(View.VISIBLE);
        renderMainUi(true);
    }

    // ------------------------------------------------------------------
    // 主界面与设置页状态渲染
    // ------------------------------------------------------------------

    private void renderMainUi(boolean animateBg) {
        // 顶栏设备名与副标题
        tvTitle.setText(displayDeviceName());
        if (connState == CONN_CONNECTED && devOn >= 0) {
            tvSubtitle.setVisibility(View.VISIBLE);
            tvSubtitle.setText(devOn == 1 ? R.string.status_on : R.string.status_off);
        } else {
            tvSubtitle.setVisibility(View.GONE);
        }

        // 环境光背景
        int bgMode;
        if (connState != CONN_CONNECTED || devOn < 0) {
            bgMode = AmbientLightBackgroundView.MODE_PENDING;
        } else if (devOn == 1) {
            bgMode = AmbientLightBackgroundView.MODE_ON;
        } else {
            bgMode = AmbientLightBackgroundView.MODE_OFF;
        }
        int effectiveBr = (devBrightness >= 1 && devBrightness <= 100 && !draggingBrightness) ? devBrightness : brightness;
        int effectiveCt = (devColorTempK >= 2700 && devColorTempK <= 6500 && !draggingTemp) ? devColorTempK : colorTempK;
        ambientBg.setLightState(bgMode, effectiveBr, effectiveCt, animateBg);
        updateStatusBarAppearance();

        // 1. 连接状态条
        switch (connState) {
            case CONN_CONNECTING:
                ivConnIcon.setIcon(MiIconView.TYPE_CONN_SPIN, 0, 0xFF2B8AFF);
                tvConnText.setText(R.string.conn_connecting);
                tvConnText.setTextColor(0xFF2B8AFF);
                btnConnAction.setVisibility(View.GONE);
                break;
            case CONN_CONNECTED:
                ivConnIcon.setIcon(MiIconView.TYPE_CONN_OK, 0, 0xFF34C77B);
                tvConnText.setText(R.string.conn_connected);
                tvConnText.setTextColor(0xFF34C77B);
                btnConnAction.setVisibility(View.VISIBLE);
                btnConnAction.setText(R.string.refresh);
                btnConnAction.setTextColor(0xFF34C77B);
                break;
            case CONN_NEED_LOGIN:
                ivConnIcon.setIcon(MiIconView.TYPE_CONN_ERR, 0, 0xFFFFBC39);
                tvConnText.setText(R.string.conn_need_login);
                tvConnText.setTextColor(0xFFFFBC39);
                btnConnAction.setVisibility(View.VISIBLE);
                btnConnAction.setText(R.string.go_login);
                btnConnAction.setTextColor(0xFFFFBC39);
                break;
            case CONN_BLE_OFF:
                ivConnIcon.setIcon(MiIconView.TYPE_CONN_ERR, 0, 0xFFFF6B57);
                tvConnText.setText(R.string.conn_ble_off);
                tvConnText.setTextColor(0xFFFF6B57);
                btnConnAction.setVisibility(View.VISIBLE);
                btnConnAction.setText(R.string.retry);
                btnConnAction.setTextColor(0xFF64A8FF);
                break;
            case CONN_DISCONNECTED:
            default:
                ivConnIcon.setIcon(MiIconView.TYPE_CONN_ERR, 0, 0xFFFF6B57);
                tvConnText.setText(R.string.conn_disconnected);
                tvConnText.setTextColor(0xFFE07A68);
                btnConnAction.setVisibility(View.VISIBLE);
                btnConnAction.setText(R.string.retry);
                btnConnAction.setTextColor(0xFF64A8FF);
                break;
        }

        boolean active = (connState == CONN_CONNECTED && devOn == 1);
        int textPrimary = active ? 0xFFF2F2F2 : (connState == CONN_CONNECTED ? 0xFFC0C0C0 : 0xFF6E6E6E);
        int textSub = active ? 0xFF909090 : 0xFF5A5A5A;

        // 2. 电源开关卡片（与米家一致：开灯态亮橙红 #FD723F + "关闭"，关灯/未连接态暗褐 + "开启"）
        if (active) {
            ivPowerIcon.setIcon(MiIconView.TYPE_POWER, 0xFFFD723F, 0xFFFFFFFF);
            tvPowerLabel.setText(R.string.power_turn_off);
            tvPowerLabel.setTextColor(0xFFF2F2F2);
        } else {
            ivPowerIcon.setIcon(MiIconView.TYPE_POWER, 0xFF4D2A1C, connState == CONN_CONNECTED ? 0xFFC48C78 : 0xFF8B6050);
            tvPowerLabel.setText(R.string.power_turn_on);
            tvPowerLabel.setTextColor(connState == CONN_CONNECTED ? 0xFFCCCCCC : 0xFF6E6E6E);
        }

        // 3. 亮度卡片
        tvBrLabel.setTextColor(textPrimary);
        if (!draggingBrightness) {
            int showBr = active ? effectiveBr : 0;
            tvBrVal.setText(showBr + "%");
            tvBrVal.setTextColor(textSub);
            sliderBrightness.setActiveOn(active);
            sliderBrightness.setProgress(showBr);
        }

        // 4. 色温调节卡片
        int amberBadge = active ? 0xFFFFBC39 : 0xFF604B1B;
        int amberFg = active ? 0xFFFFFFFF : 0xFF9C8752;
        ivCtIcon.setIcon(MiIconView.TYPE_EYEDROPPER, amberBadge, amberFg);
        tvCtTitle.setTextColor(textPrimary);
        if (devColorTempK >= 2700 && devColorTempK <= 6500) {
            tvCtSub.setText(getString(R.string.color_temp_sub, devColorTempK));
        } else {
            tvCtSub.setText(R.string.color_temp_unknown);
        }
        tvCtSub.setTextColor(textSub);

        // 5. 我的模式（4 个圆点）
        tvModesTitle.setTextColor(textPrimary);
        for (int i = 0; i < 4; i++) {
            presetViews[i].setPreset(myModes[i].brightness, myModes[i].kelvin);
            presetViews[i].setState(active, selectedModeIndex == i);
        }

        // 6. 定时 + 情景模式
        int rowBadge = (connState == CONN_CONNECTED) ? 0xFFFFBC39 : 0xFF604B1B;
        int rowFg = (connState == CONN_CONNECTED) ? 0xFFFAF3E0 : 0xFF9C8752;
        ivTimerIcon.setIcon(MiIconView.TYPE_CLOCK, rowBadge, rowFg);
        ivSceneIcon.setIcon(MiIconView.TYPE_SCENE, rowBadge, rowFg);
        tvTimerTitle.setTextColor(connState == CONN_CONNECTED ? 0xFFF0F0F0 : 0xFF6E6E6E);
        tvSceneTitle.setTextColor(connState == CONN_CONNECTED ? 0xFFF0F0F0 : 0xFF6E6E6E);
        if (devDelayOffMin > 0) {
            tvTimerSub.setVisibility(View.VISIBLE);
            tvTimerSub.setText(devDelayOffMin + " 分钟后自动关灯");
        } else {
            tvTimerSub.setVisibility(View.GONE);
        }
    }

    private void renderSettingsUi() {
        tvSetDelayVal.setText(devDelayOffMin > 0 ? (devDelayOffMin + " 分钟后关灯") : "未开启");

        updatingSettingsUi = true;
        swLingdong.setChecked(devSmartSwitch == 1);
        if (swAutoUpdate != null) {
            swAutoUpdate.setChecked(AppUpdater.isAutoCheckEnabled(this));
        }
        updatingSettingsUi = false;
        updateAwaySettingsUi();

        if (!devPowerupKnown) {
            tvSetDefaultVal.setText(bleDirectReady() ? "读取中…" : "连接后同步");
        } else {
            String p1 = devInitPowerOn ? "通电开灯" : "通电关灯";
            String p2 = devSaveLastState ? "恢复断电前" : "默认灯光";
            tvSetDefaultVal.setText(p1 + " · " + p2);
        }

        String mac = selectedDeviceMac();
        String devSummary;
        if (cloudLabels.isEmpty()) {
            devSummary = mac.isEmpty() ? "未选择设备" : ("MAC " + mac);
        } else {
            devSummary = mac.isEmpty() ? displayDeviceName() : (displayDeviceName() + " (" + mac + ")");
        }
        tvSetDevice.setText(devSummary);

        String cs;
        if (connState == CONN_CONNECTED) cs = "已直连";
        else if (connState == CONN_CONNECTING) cs = "连接中…";
        else if (connState == CONN_BLE_OFF) cs = "蓝牙未开";
        else cs = "未连接";
        tvSetConnState.setText(cs);

        if (session != null && meshKeysReady) {
            tvSetAccount.setText("已登录 UID " + session.userId + " · " + cloudLabels.size() + " 台设备");
        } else if (session != null) {
            tvSetAccount.setText("已登录 UID " + session.userId + "（等待密钥）");
        } else if (localKeyMode && meshKeysReady) {
            tvSetAccount.setText("本地密钥模式（无需账号登录）");
        } else {
            tvSetAccount.setText("未登录，点击登录小米账号");
        }

        if (tvSetVersion != null && tvSetUpdateBadge != null) {
            String curName = AppUpdater.getCurrentVersionName(this);
            int curCode = AppUpdater.getCurrentVersionCode(this);
            boolean hasNewer = latestRelease != null && AppUpdater.isNewer(latestRelease, curName, curCode);
            if (updateChecking) {
                tvSetVersion.setText("当前版本 v" + curName + " (Build " + curCode + ") · 检查中…");
                tvSetVersion.setTextColor(0xFF888888);
                tvSetUpdateBadge.setText("检查中");
                tvSetUpdateBadge.setTextColor(0xFF888888);
            } else if (hasNewer) {
                tvSetVersion.setText("当前 v" + curName + " → 发现新版本 v" + latestRelease.versionName);
                tvSetVersion.setTextColor(0xFFFFBC39);
                tvSetUpdateBadge.setText("立即更新");
                tvSetUpdateBadge.setTextColor(0xFFFFBC39);
            } else {
                tvSetVersion.setText("当前版本 v" + curName + " (Build " + curCode + ")");
                tvSetVersion.setTextColor(0xFF888888);
                tvSetUpdateBadge.setText(latestRelease != null ? "已是最新" : "检查");
                tvSetUpdateBadge.setTextColor(0xFF888888);
            }
        }
    }

    private void updateAwaySettingsUi() {
        if (swAwayMonitor == null && swAwayMain == null && tvAwayStatus == null && tvAwaySummary == null) return;
        boolean enabled = AwaySettings.enabled(this);
        updatingSettingsUi = true;
        if (swAwayMonitor != null) swAwayMonitor.setChecked(enabled);
        if (swAwayMain != null) swAwayMain.setChecked(enabled);
        updatingSettingsUi = false;
        String status = AwaySettings.status(this);
        if (AwaySettings.hasWork(this)) {
            long confirmed = AwaySettings.confirmedAt(this);
            String last = confirmed == 0 ? "尚无回读确认" : "最后确认 "
                    + new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(confirmed));
            status = AwaySettings.minutes(this) + " 分钟 · " + last + " · " + status;
        }
        if (tvAwayStatus != null) tvAwayStatus.setText(status);
        if (tvAwaySummary != null) {
            if (AwaySettings.cancelling(this)) tvAwaySummary.setText("正在确认取消（点击可重试或强制关闭）");
            else if (enabled) tvAwaySummary.setText(AwaySettings.minutes(this) + " 分钟延时 · " + AwaySettings.status(this));
            else tvAwaySummary.setText(status.contains("强制本地关闭") ? status : "关闭");
        }
    }

    private void onAwayRowClicked() {
        if (AwaySettings.cancelling(this)) {
            showAwayCancelPendingDialog();
            return;
        }
        if (AwaySettings.enabled(this) && !bleDirectReady()) {
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("离家自动关灯（当前未连接）")
                    .setMessage("当前状态：" + AwaySettings.status(this)
                            + "\n\n延时：" + AwaySettings.minutes(this) + " 分钟\n绑定灯泡：" + AwaySettings.mac(this))
                    .setPositiveButton("立即重连", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) { connectSelectedBulb(); }
                    })
                    .setNeutralButton("关闭离家关灯", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) { disableAwayMonitor(); }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        showAwayMonitorDialog();
    }

    private void showAwayMonitorDialog() {
        String owner = AwaySettings.owner(this);
        boolean allowedOwner = AwaySettings.OWNER_NONE.equals(owner)
                || (AwaySettings.OWNER_ACTIVITY.equals(owner) && AwaySettings.matches(this, selectedDeviceMac()));
        if (!bleDirectReady() || !allowedOwner) {
            Toast.makeText(this, "请先让当前灯泡 BLE 连接就绪，再启用离家关灯", Toast.LENGTH_LONG).show();
            revertAwaySwitch();
            return;
        }
        if (!meshKeysReady || currentLtmk == null || currentLtmk.length() != 64) {
            Toast.makeText(this, "请先登录或导入灯泡密钥", Toast.LENGTH_LONG).show();
            revertAwaySwitch();
            return;
        }
        final String mac = selectedDeviceMac();
        if (mac == null || !mac.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) {
            Toast.makeText(this, "请先选择一个有 BLE MAC 的灯泡", Toast.LENGTH_LONG).show();
            revertAwaySwitch();
            return;
        }
        final NumberPicker picker = new NumberPicker(this);
        picker.setMinValue(2);
        picker.setMaxValue(10);
        picker.setValue(Math.max(2, Math.min(10, awayMinutes)));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(8), dp(22), dp(2));
        TextView note = new TextView(this);
        note.setText("固定绑定当前灯泡。App 前台连接时每30秒写入并回读灯泡自身倒计时；进入后台前先启动前台服务再交接连接。任何续期失败都可能让灯泡按最后一次倒计时关灯。Android Doze/OEM 仍可能暂停服务。默认延时3分钟，范围2–10分钟。\n\n灯泡：" + mac);
        note.setTextColor(0xFFAAAAAA);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        box.addView(note, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(picker, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        boolean alreadyEnabled = AwaySettings.enabled(this);
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("离家关灯（尽力续期）")
                .setView(box)
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override public void onCancel(DialogInterface dialog) { revertAwaySwitch(); }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { revertAwaySwitch(); }
                })
                .setPositiveButton(alreadyEnabled ? "保存" : "启用", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        awayMinutes = picker.getValue();
                        try {
                            AwaySettings.enable(MainActivity.this, mac, currentLtmk, awayMinutes);
                        } catch (RuntimeException e) {
                            Toast.makeText(MainActivity.this, e.getMessage(), Toast.LENGTH_LONG).show();
                            revertAwaySwitch();
                            return;
                        }
                        awayTimerTarget = mac;
                        awayTimer.configure(true, false, awayMinutes);
                        awayTimer.connected(true);
                        awayTimer.tick(android.os.SystemClock.elapsedRealtime());
                        AwaySettings.owner(MainActivity.this, AwaySettings.OWNER_ACTIVITY);
                        int seq = AwaySettings.nextHandoffSeq(MainActivity.this);
                        startAwayService(AwayMonitorService.ACTION_ARM, seq);
                        updateAwaySettingsUi();
                    }
                });
        if (alreadyEnabled) {
            builder.setNeutralButton("关闭离家关灯", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dialog, int which) { disableAwayMonitor(); }
            });
        }
        builder.show();
    }

    private void showAwayCancelPendingDialog() {
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("离家关灯正在取消")
                .setMessage("正在尝试连接灯泡将设备内倒计时清零。未收到灯泡回读确认前，原倒计时仍可能触发关灯。\n\n若灯泡已断电或不在身边，可选择“强制本地关闭”。")
                .setPositiveButton("重试连接并取消", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String owner = AwaySettings.owner(MainActivity.this);
                        if (AwayMonitorService.isRunning()
                                && (AwaySettings.OWNER_SERVICE.equals(owner) || AwaySettings.OWNER_PENDING.equals(owner))) {
                            requestActivityTakeover();
                        } else if (bleDirectReady() && awayTimer != null && AwaySettings.matches(MainActivity.this, selectedDeviceMac())) {
                            AwaySettings.owner(MainActivity.this, AwaySettings.OWNER_ACTIVITY);
                            purgeAwayTimerCommands();
                            awayTimer.configure(false, true, AwaySettings.minutes(MainActivity.this));
                            awayTimer.connected(true);
                            awayTimer.tick(android.os.SystemClock.elapsedRealtime());
                        } else {
                            AwaySettings.owner(MainActivity.this, AwaySettings.OWNER_ACTIVITY);
                            connectSelectedBulb();
                        }
                        updateAwaySettingsUi();
                    }
                })
                .setNeutralButton("强制本地关闭", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { forceCloseAwayMonitor(); }
                })
                .setNegativeButton("继续等待", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { updateAwaySettingsUi(); }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override public void onCancel(DialogInterface dialog) { updateAwaySettingsUi(); }
                })
                .show();
    }

    private void disableAwayMonitor() {
        if (!AwaySettings.hasWork(this)) { revertAwaySwitch(); return; }
        AwaySettings.disable(this);
        awayTimerTarget = AwaySettings.mac(this);
        String owner = AwaySettings.owner(this);
        if (AwayMonitorService.isRunning()
                && (AwaySettings.OWNER_SERVICE.equals(owner) || AwaySettings.OWNER_PENDING.equals(owner))) {
            requestActivityTakeover();
        } else {
            AwaySettings.owner(this, AwaySettings.OWNER_ACTIVITY);
            if (awayTimer != null && bleDirectReady() && AwaySettings.matches(this, selectedDeviceMac())) {
                awayTakeoverPending = false;
                purgeAwayTimerCommands();
                awayTimer.configure(false, true, AwaySettings.minutes(this));
                awayTimer.connected(true);
                awayTimer.tick(android.os.SystemClock.elapsedRealtime());
            } else {
                AwaySettings.status(this, "正在连接灯泡以确认取消倒计时…（再次点击可强制本地关闭）");
                if (meshKeysReady && !currentLtmk.isEmpty() && ble.isEnabled() && hasAllPermissions()
                        && connState != CONN_CONNECTING) {
                    connectSelectedBulb();
                }
            }
        }
        updateAwaySettingsUi();
    }

    private void forceCloseAwayMonitor() {
        purgeAwayTimerCommands();
        if (awayTimer != null) {
            awayTimer.configure(false, false, awayMinutes);
            awayTimer.connected(false);
        }
        awayTakeoverPending = false;
        awayServiceArmed = false;
        main.removeCallbacks(awayTakeoverWatchdog);
        main.removeCallbacks(awayAutoReconnectTask);
        AwaySettings.nextHandoffSeq(this);
        AwaySettings.clear(this, "已强制本地关闭（未向灯泡确认取消，原倒计时可能仍生效）");
        AwaySettings.owner(this, AwaySettings.OWNER_NONE);
        stopAwayService();
        updateAwaySettingsUi();
        renderMainUi(false);
        renderSettingsUi();
        if (foregroundVisible && !bleDirectReady() && connState != CONN_CONNECTING
                && meshKeysReady && !currentLtmk.isEmpty() && ble.isEnabled() && hasAllPermissions()
                && !selectedDeviceMac().isEmpty()) {
            connectSelectedBulb();
        }
    }

    private void revertAwaySwitch() {
        updateAwaySettingsUi();
    }

    private void connectStateForAway() {
        connState = CONN_DISCONNECTED;
        renderMainUi(false);
        renderSettingsUi();
    }

    private boolean startAwayService(String action, int handoffSeq) {
        Intent intent = new Intent(this, AwayMonitorService.class).setAction(action);
        if (handoffSeq > 0) intent.putExtra(AwayMonitorService.EXTRA_HANDOFF_SEQ, handoffSeq);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
            else startService(intent);
            awayServiceArmed = true;
            return true;
        } catch (RuntimeException e) {
            awayServiceArmed = false;
            AwaySettings.log("[ui] startAwayService failed action=" + action + " err=" + e.getClass().getSimpleName());
            AwaySettings.status(this, "前台服务启动失败；设备倒计时可能仍有效");
            updateAwaySettingsUi();
            return false;
        }
    }

    private void stopAwayService() {
        awayServiceArmed = false;
        try {
            stopService(new Intent(this, AwayMonitorService.class));
        } catch (RuntimeException ignore) { }
    }

    private void reconcileAwayOnForeground(boolean allowConnect) {
        String owner = AwaySettings.owner(this);
        boolean svcRunning = AwayMonitorService.isRunning();
        if (!svcRunning && (AwaySettings.OWNER_SERVICE.equals(owner) || AwaySettings.OWNER_PENDING.equals(owner))) {
            AwaySettings.log("[ui] service not running, healing stale owner=" + owner);
            owner = AwaySettings.hasWork(this) ? AwaySettings.OWNER_ACTIVITY : AwaySettings.OWNER_NONE;
            AwaySettings.owner(this, owner);
            awayTakeoverPending = false;
            main.removeCallbacks(awayTakeoverWatchdog);
        }
        if (!AwaySettings.hasWork(this)) {
            if (!AwaySettings.OWNER_NONE.equals(owner)) {
                if (svcRunning) {
                    requestActivityTakeover();
                    return;
                }
                AwaySettings.owner(this, AwaySettings.OWNER_NONE);
            }
        } else {
            if (AwaySettings.OWNER_SERVICE.equals(owner) || AwaySettings.OWNER_PENDING.equals(owner)) {
                requestActivityTakeover();
                return;
            }
            AwaySettings.owner(this, AwaySettings.OWNER_ACTIVITY);
            if (!svcRunning && hasAllPermissions()) {
                int seq = AwaySettings.nextHandoffSeq(this);
                startAwayService(AwayMonitorService.ACTION_ARM, seq);
            }
        }
        updateAwaySettingsUi();
        if (allowConnect && meshKeysReady && !currentLtmk.isEmpty() && ble.isEnabled() && hasAllPermissions()
                && !bleDirectReady() && connState != CONN_CONNECTING && !awayTakeoverPending
                && !selectedDeviceMac().isEmpty()) {
            connectSelectedBulb();
        } else {
            renderMainUi(false);
            renderSettingsUi();
        }
    }

    private void requestActivityTakeover() {
        if (!AwayMonitorService.isRunning()) {
            awayTakeoverPending = false;
            main.removeCallbacks(awayTakeoverWatchdog);
            AwaySettings.owner(this, AwaySettings.hasWork(this)
                    ? AwaySettings.OWNER_ACTIVITY : AwaySettings.OWNER_NONE);
            if (foregroundVisible && meshKeysReady && !currentLtmk.isEmpty() && ble.isEnabled()
                    && hasAllPermissions() && !selectedDeviceMac().isEmpty()) {
                connectSelectedBulb();
            }
            return;
        }
        if (awayTakeoverPending) return;
        int seq = AwaySettings.nextHandoffSeq(this);
        awayTakeoverPending = true;
        awayTimerTarget = AwaySettings.mac(this);
        if (meshKeysReady && !currentLtmk.isEmpty() && ble.isEnabled() && hasAllPermissions()) {
            connState = CONN_CONNECTING;
            renderMainUi(false);
        }
        main.removeCallbacks(awayTakeoverWatchdog);
        main.postDelayed(awayTakeoverWatchdog, 1500L);
        if (!startAwayService(AwayMonitorService.ACTION_PREPARE, seq)) {
            main.removeCallbacks(awayTakeoverWatchdog);
            awayTakeoverPending = false;
            AwaySettings.owner(this, AwaySettings.hasWork(this)
                    ? AwaySettings.OWNER_ACTIVITY : AwaySettings.OWNER_NONE);
            if (foregroundVisible && meshKeysReady && !currentLtmk.isEmpty() && ble.isEnabled()
                    && hasAllPermissions() && !selectedDeviceMac().isEmpty()) {
                connectSelectedBulb();
            }
        }
    }

    private void registerAwayReceiver() {
        if (awayReceiverRegistered) return;
        awayReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent == null ? "" : intent.getAction();
                if (AwayMonitorService.ACTION_OWNER_READY.equals(action)) {
                    boolean wasTakeover = awayTakeoverPending;
                    main.removeCallbacks(awayTakeoverWatchdog);
                    AwaySettings.owner(MainActivity.this, AwaySettings.OWNER_ACTIVITY);
                    awayTakeoverPending = false;
                    if (foregroundVisible && meshKeysReady && !currentLtmk.isEmpty()
                            && hasAllPermissions() && ble.isEnabled() && !selectedDeviceMac().isEmpty()) {
                        connectSelectedBulb();
                    } else {
                        if (wasTakeover && !bleDirectReady()) {
                            connState = (!meshKeysReady || currentLtmk.isEmpty()) ? CONN_NEED_LOGIN
                                    : (!ble.isEnabled() ? CONN_BLE_OFF : CONN_DISCONNECTED);
                        }
                        renderMainUi(false);
                        renderSettingsUi();
                    }
                } else if (AwayMonitorService.ACTION_RELEASED.equals(action)) {
                    boolean wasTakeover = awayTakeoverPending;
                    main.removeCallbacks(awayTakeoverWatchdog);
                    awayTakeoverPending = false;
                    awayServiceArmed = false;
                    AwaySettings.owner(MainActivity.this, AwaySettings.OWNER_NONE);
                    if (foregroundVisible && !bleDirectReady() && (wasTakeover || connState != CONN_CONNECTING)
                            && meshKeysReady && !currentLtmk.isEmpty() && hasAllPermissions()
                            && ble.isEnabled() && !selectedDeviceMac().isEmpty()) {
                        connectSelectedBulb();
                    } else {
                        if (wasTakeover && !bleDirectReady()) {
                            connState = (!meshKeysReady || currentLtmk.isEmpty()) ? CONN_NEED_LOGIN
                                    : (!ble.isEnabled() ? CONN_BLE_OFF : CONN_DISCONNECTED);
                        }
                        renderMainUi(false);
                        renderSettingsUi();
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(AwayMonitorService.ACTION_OWNER_READY);
        filter.addAction(AwayMonitorService.ACTION_RELEASED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(awayReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(awayReceiver, filter);
        awayReceiverRegistered = true;
    }

    private void unregisterAwayReceiver() {
        if (!awayReceiverRegistered || awayReceiver == null) return;
        try { unregisterReceiver(awayReceiver); } catch (RuntimeException ignore) { }
        awayReceiverRegistered = false;
    }

    private boolean enqueueAwayTimerCommand(boolean power, int value, String tag) {
        if (Looper.myLooper() != Looper.getMainLooper() || !bleDirectReady() || ctl == null || fe95 == null
                || tag == null || !tag.startsWith("away:")
                || !AwaySettings.matches(this, selectedDeviceMac())) return false;
        byte[] plain;
        String what;
        if (power) {
            plain = value < 0 ? ctl.buildYglcGetOn() : ctl.buildYglcSetOn(value == 1);
            what = value < 0 ? "离家计时器GET开关" : "离家计时器SET开关=" + value;
        } else {
            plain = value < 0 ? ctl.buildYglcGetDelayOff() : ctl.buildYglcSetDelayOff(value);
            what = value < 0 ? "离家计时器GET延时" : "离家计时器SET延时=" + value;
        }
        Iterator<BleCmd> it = bleCmdQueue.iterator();
        while (it.hasNext()) if (tag.equals(it.next().key)) it.remove();
        fe95.cancelPendingMiotBle(tag);
        bleCmdQueue.addFirst(new BleCmd(tag, plain, what));
        pumpBleCmd(bleSessionGen);
        return true;
    }

    private void discardAwayTimerCommand(final String tag) {
        if (tag == null) return;
        Runnable discard = new Runnable() {
            @Override public void run() {
                Iterator<BleCmd> it = bleCmdQueue.iterator();
                while (it.hasNext()) if (tag.equals(it.next().key)) it.remove();
                if (fe95 != null) fe95.cancelPendingMiotBle(tag);
                pumpBleCmd(bleSessionGen);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) discard.run(); else main.post(discard);
    }

    private void purgeAwayTimerCommands() {
        Runnable purge = new Runnable() {
            @Override public void run() {
                ArrayList<String> tags = new ArrayList<String>();
                Iterator<BleCmd> it = bleCmdQueue.iterator();
                while (it.hasNext()) {
                    String key = it.next().key;
                    if (key.startsWith("away:")) { tags.add(key); it.remove(); }
                }
                if (fe95 != null) for (String tag : tags) fe95.cancelPendingMiotBle(tag);
                pumpBleCmd(bleSessionGen);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) purge.run(); else main.post(purge);
    }

    private String displayDeviceName() {
        if (selectedIndex >= 0 && selectedIndex < cloudDetails.size()) {
            try {
                JSONObject dump = new JSONObject(cloudDetails.get(selectedIndex));
                JSONObject dev = dump.optJSONObject("device");
                if (dev == null) dev = dump;
                String name = dev.optString("name", "").trim();
                if (!name.isEmpty()) return name;
            } catch (Exception ignore) {
            }
        }
        return getString(R.string.bulb_title);
    }

    // ------------------------------------------------------------------
    // 功能弹窗：定时/延时关灯（03 03）、默认状态（03 0B）、设备选择、登录、扫描、日志
    // ------------------------------------------------------------------

    private void showDelayOffDialog() {
        LinearLayout root = createDarkSheetContainer();
        TextView title = makeDialogTitle("延时关灯");
        root.addView(title);

        final TextView tvCur = new TextView(this);
        tvCur.setTextColor(0xFF999999);
        tvCur.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvCur.setGravity(Gravity.CENTER);
        tvCur.setText(devDelayOffMin > 0 ? ("当前已设置：" + devDelayOffMin + " 分钟后自动关灯") : "当前未开启延时关灯");
        LinearLayout.LayoutParams curLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        curLp.topMargin = dp(6);
        curLp.bottomMargin = dp(16);
        root.addView(tvCur, curLp);

        // 开关行
        LinearLayout swRow = new LinearLayout(this);
        swRow.setOrientation(LinearLayout.HORIZONTAL);
        swRow.setGravity(Gravity.CENTER_VERTICAL);
        swRow.setPadding(dp(4), dp(8), dp(4), dp(12));
        TextView tvSw = new TextView(this);
        tvSw.setText("开启延时关灯");
        tvSw.setTextColor(0xFFF0F0F0);
        tvSw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        swRow.addView(tvSw, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final Switch swEnable = new Switch(this);
        swEnable.setChecked(devDelayOffMin > 0);
        swRow.addView(swEnable);
        root.addView(swRow);

        final int[] chosenMin = new int[]{devDelayOffMin > 0 ? devDelayOffMin : 15};

        final TextView tvMinLabel = new TextView(this);
        tvMinLabel.setTextColor(0xFFFFBC39);
        tvMinLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvMinLabel.setGravity(Gravity.CENTER);
        tvMinLabel.setText(swEnable.isChecked() ? (chosenMin[0] + " 分钟后自动关灯") : "关闭延时关灯");
        tvMinLabel.setTextColor(swEnable.isChecked() ? 0xFFFFBC39 : 0xFF8E8E8E);
        swEnable.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (isChecked) {
                    tvMinLabel.setText(chosenMin[0] + " 分钟后自动关灯");
                    tvMinLabel.setTextColor(0xFFFFBC39);
                } else {
                    tvMinLabel.setText("关闭延时关灯");
                    tvMinLabel.setTextColor(0xFF8E8E8E);
                }
            }
        });
        LinearLayout.LayoutParams minLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        minLp.topMargin = dp(4);
        minLp.bottomMargin = dp(10);
        root.addView(tvMinLabel, minLp);

        final SeekBar sb = new SeekBar(this);
        sb.setMax(59); // 0..59 -> 1..60 min
        sb.setProgress(Math.max(0, Math.min(59, chosenMin[0] - 1)));
        root.addView(sb);

        // 快捷预设按钮行
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipsLp.topMargin = dp(14);
        chipsLp.bottomMargin = dp(18);
        int[] presets = new int[]{5, 10, 15, 30, 45, 60};
        for (int i = 0; i < presets.length; i++) {
            final int m = presets[i];
            TextView chip = new TextView(this);
            chip.setText(m + "分");
            chip.setTextColor(0xFFE0E0E0);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            chip.setGravity(Gravity.CENTER);
            chip.setBackgroundResource(R.drawable.bg_mi_pill_btn);
            chip.setPadding(dp(8), dp(7), dp(8), dp(7));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) clp.leftMargin = dp(6);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    swEnable.setChecked(true);
                    chosenMin[0] = m;
                    sb.setProgress(m - 1);
                    tvMinLabel.setText(m + " 分钟后自动关灯");
                }
            });
            chips.addView(chip, clp);
        }
        root.addView(chips, chipsLp);

        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int m = progress + 1;
                chosenMin[0] = m;
                tvMinLabel.setText(m + " 分钟后自动关灯");
                if (fromUser && !swEnable.isChecked()) {
                    swEnable.setChecked(true);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        final AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setView(root)
                .create();

        LinearLayout btnRow = makeSheetButtonRow("取消", "确定",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dlg.dismiss();
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!bleDirectReady()) {
                            Toast.makeText(MainActivity.this, "请先蓝牙直连灯泡后再设置延时关灯", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        int targetMin = swEnable.isChecked() ? chosenMin[0] : 0;
                        devDelayOffMin = targetMin;
                        enqueueBleCmd("set:3:3", ctl.buildYglcSetDelayOff(targetMin), "延时关灯=" + targetMin + "分");
                        enqueueBleCmd("get:3:3", ctl.buildYglcGetDelayOff(), "回读延时关灯");
                        main.removeCallbacks(delayPollTask);
                        if (targetMin > 0) {
                            main.postDelayed(delayPollTask, 15000L);
                        }
                        renderMainUi(false);
                        renderSettingsUi();
                        Toast.makeText(MainActivity.this,
                                targetMin > 0 ? ("已设置 " + targetMin + " 分钟后自动关灯") : "已关闭延时关灯",
                                Toast.LENGTH_SHORT).show();
                        dlg.dismiss();
                    }
                });
        root.addView(btnRow);
        styleDarkDialogWindow(dlg);
        dlg.show();
    }

    private void showDefaultStateDialog() {
        LinearLayout root = createDarkSheetContainer();
        root.addView(makeDialogTitle("默认状态"));

        TextView desc = new TextView(this);
        desc.setText("选择通电后灯光的状态（写入灯泡固件，断电重启生效）");
        desc.setTextColor(0xFF8C8C8C);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        desc.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(6);
        dlp.bottomMargin = dp(16);
        root.addView(desc, dlp);

        final Switch swPowerOn = addToggleRow(root, "通电后默认开灯", "关闭则每次通电保持关灯状态", devInitPowerOn);
        final Switch swSaveLast = addToggleRow(root, "恢复断电前灯光", "开启后自动记忆断电前亮度与色温；关闭则恢复到默认灯光", devSaveLastState);

        final AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setView(root)
                .create();

        // 保存当前灯光为默认灯光按钮
        TextView btnSaveCur = new TextView(this);
        btnSaveCur.setText("将设备当前灯光保存为默认灯光");
        btnSaveCur.setTextColor(0xFFFFBC39);
        btnSaveCur.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btnSaveCur.setGravity(Gravity.CENTER);
        btnSaveCur.setBackgroundResource(R.drawable.bg_mi_pill_btn);
        btnSaveCur.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sclp.topMargin = dp(10);
        sclp.bottomMargin = dp(14);
        btnSaveCur.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!bleDirectReady()) {
                    Toast.makeText(MainActivity.this, "请先蓝牙直连灯泡", Toast.LENGTH_SHORT).show();
                    return;
                }
                boolean initOn = swPowerOn.isChecked();
                devInitPowerOn = initOn;
                devSaveLastState = false;
                devPowerupKnown = true;
                swSaveLast.setChecked(false);
                enqueueBleCmd("set:3:11", ctl.buildYglcSetPowerup(initOn, false, true), "保存当前灯光为默认灯光");
                enqueueBleCmd("get:3:11", ctl.buildYglcGetPowerup(), "回读默认状态");
                renderSettingsUi();
                Toast.makeText(MainActivity.this, "保存成功", Toast.LENGTH_SHORT).show();
            }
        });
        root.addView(btnSaveCur, sclp);

        LinearLayout btnRow = makeSheetButtonRow("取消", "保存设置",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dlg.dismiss();
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!bleDirectReady()) {
                            Toast.makeText(MainActivity.this, "请先蓝牙直连灯泡", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        boolean initOn = swPowerOn.isChecked();
                        boolean saveLast = swSaveLast.isChecked();
                        devInitPowerOn = initOn;
                        devSaveLastState = saveLast;
                        devPowerupKnown = true;
                        enqueueBleCmd("set:3:11", ctl.buildYglcSetPowerup(initOn, saveLast, false),
                                "默认状态 initOn=" + initOn + " saveLast=" + saveLast);
                        enqueueBleCmd("get:3:11", ctl.buildYglcGetPowerup(), "回读默认状态");
                        renderSettingsUi();
                        Toast.makeText(MainActivity.this, "默认状态已更新", Toast.LENGTH_SHORT).show();
                        dlg.dismiss();
                    }
                });
        root.addView(btnRow);
        styleDarkDialogWindow(dlg);
        dlg.show();
    }

    private Switch addToggleRow(LinearLayout parent, String title, String sub, boolean checked) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(10), dp(4), dp(10));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tvT = new TextView(this);
        tvT.setText(title);
        tvT.setTextColor(0xFFF0F0F0);
        tvT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        col.addView(tvT);

        TextView tvS = new TextView(this);
        tvS.setText(sub);
        tvS.setTextColor(0xFF7D7D7D);
        tvS.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(2);
        col.addView(tvS, slp);

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.rightMargin = dp(10);
        row.addView(col, clp);

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    private void showDevicePickerDialog() {
        if (AwaySettings.hasWork(this) || AwaySettings.OWNER_PENDING.equals(AwaySettings.owner(this))) {
            Toast.makeText(this, "离家关灯正在运行或等待取消确认，暂不能切换灯泡", Toast.LENGTH_LONG).show();
            return;
        }
        if (cloudLabels.isEmpty()) {
            Toast.makeText(this, "尚无云端灯泡列表，请先登录小米账号", Toast.LENGTH_SHORT).show();
            showLoginDialog();
            return;
        }
        String[] items = cloudLabels.toArray(new String[0]);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("选择米家 Mesh 灯泡")
                .setSingleChoiceItems(items, Math.max(0, Math.min(selectedIndex, items.length - 1)),
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                selectCloudDevice(which);
                                dialog.dismiss();
                                pageSettings.setVisibility(View.GONE);
                                connectSelectedBulb();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showLoginDialog() {
        if (AwaySettings.hasWork(this) || AwaySettings.OWNER_PENDING.equals(AwaySettings.owner(this))) {
            Toast.makeText(this, "请先关闭离家关灯并确认原灯泡倒计时已取消，再登录或刷新密钥", Toast.LENGTH_LONG).show();
            return;
        }
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = createDarkSheetContainer();
        scroll.addView(root);

        root.addView(makeDialogTitle("小米账号登录"));

        dlgLoginState = new TextView(this);
        dlgLoginState.setTextColor(0xFFFFBC39);
        dlgLoginState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        dlgLoginState.setGravity(Gravity.CENTER);
        dlgLoginState.setText(session != null
                ? ("当前已登录 UID " + session.userId + "（可重新登录刷新密钥）")
                : "登录米家账号以拉取蓝牙 Mesh 密钥与设备列表");
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(6);
        stLp.bottomMargin = dp(14);
        root.addView(dlgLoginState, stLp);

        dlgEtUser = makeDarkEditText("小米账号（手机号 / 邮箱 / ID）", InputType.TYPE_CLASS_TEXT);
        root.addView(dlgEtUser, marginBottomLp(10));

        dlgEtPass = makeDarkEditText("密码", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(dlgEtPass, marginBottomLp(12));

        TextView btnImportKey = makeGrayPillButton("已有密钥？从 JSON 文件导入（免账号登录）");
        btnImportKey.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                startActivityForResult(intent, REQ_IMPORT_LTMK);
            }
        });
        root.addView(btnImportKey, marginBottomLp(10));

        TextView btnPw = makeAmberPillButton("账号密码登录");
        btnPw.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startPasswordLogin();
            }
        });
        root.addView(btnPw, marginBottomLp(12));

        // 短信 OTP 面板（触发二次验证时显示）
        LinearLayout otpWrap = new LinearLayout(this);
        otpWrap.setOrientation(LinearLayout.VERTICAL);
        otpWrap.setVisibility(otpNotificationUrl.isEmpty() ? View.GONE : View.VISIBLE);
        dlgOtpPanel = otpWrap;

        dlgEtOtp = makeDarkEditText("短信验证码（6 位）", InputType.TYPE_CLASS_NUMBER);
        otpWrap.addView(dlgEtOtp, marginBottomLp(8));

        LinearLayout otpBtns = makeSheetButtonRow("发送短信验证码", "验证并登录",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        otpSendSms();
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        otpVerify();
                    }
                });
        otpWrap.addView(otpBtns);
        root.addView(otpWrap, marginBottomLp(12));

        // 分割线 + 扫码登录
        View div = new View(this);
        div.setBackgroundColor(0xFF2B2B2B);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        divLp.topMargin = dp(4);
        divLp.bottomMargin = dp(12);
        root.addView(div, divLp);

        dlgBtnQr = makeGrayPillButton("米家 App 扫码登录");
        dlgBtnQr.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startQrLogin();
            }
        });
        root.addView(dlgBtnQr, marginBottomLp(10));

        dlgIvQr = new ImageView(this);
        dlgIvQr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        dlgIvQr.setBackgroundColor(0xFFFFFFFF);
        dlgIvQr.setPadding(dp(8), dp(8), dp(8), dp(8));
        dlgIvQr.setVisibility(View.GONE);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(dp(200), dp(200));
        qrLp.gravity = Gravity.CENTER_HORIZONTAL;
        qrLp.bottomMargin = dp(12);
        root.addView(dlgIvQr, qrLp);

        final AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setView(scroll)
                .create();
        loginDialog = dlg;

        TextView btnClose = makeGrayPillButton("关闭");
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
            }
        });
        root.addView(btnClose);

        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                loginDialog = null;
                dlgLoginState = null;
                dlgOtpPanel = null;
                dlgEtUser = null;
                dlgEtPass = null;
                dlgEtOtp = null;
                dlgBtnQr = null;
                dlgIvQr = null;
            }
        });
        styleDarkDialogWindow(dlg);
        dlg.show();
    }

    private void showBleScanDialog() {
        if (AwaySettings.hasWork(this) || AwaySettings.OWNER_PENDING.equals(AwaySettings.owner(this))) {
            Toast.makeText(this, "离家关灯仍绑定原灯泡；请先取消并确认原倒计时", Toast.LENGTH_LONG).show();
            return;
        }
        if (!meshKeysReady) {
            Toast.makeText(this, R.string.need_login_first, Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout root = createDarkSheetContainer();
        root.addView(makeDialogTitle("扫描附近蓝牙设备"));

        dlgScanHint = new TextView(this);
        dlgScanHint.setTextColor(0xFF999999);
        dlgScanHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        dlgScanHint.setGravity(Gravity.CENTER);
        dlgScanHint.setText("点击列表中的灯泡即可发起 FE95 直连");
        root.addView(dlgScanHint, marginBottomLp(10));

        dlgScanBtn = makeAmberPillButton(ble.isScanning() ? "停止扫描" : "开始扫描");
        root.addView(dlgScanBtn, marginBottomLp(10));

        ListView lv = new ListView(this);
        scanAdapter = new DeviceAdapter();
        lv.setAdapter(scanAdapter);
        lv.setDividerHeight(1);
        LinearLayout.LayoutParams lvLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260));
        lvLp.bottomMargin = dp(12);
        root.addView(lv, lvLp);

        final AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setView(root)
                .create();
        scanDialog = dlg;

        dlgScanBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ble.isScanning()) {
                    ble.stopScan();
                } else if (!ble.isEnabled()) {
                    Toast.makeText(MainActivity.this, R.string.ble_off, Toast.LENGTH_LONG).show();
                } else if (!hasAllPermissions()) {
                    pendingScanAfterPerm = true;
                    requestPermissions();
                } else {
                    scanAdapter.clearAll();
                    ble.startScan();
                }
            }
        });

        lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                BleBulbManager.DeviceInfo it = scanAdapter.getItem(position);
                if (it == null) return;
                ble.stopScan();
                if (localKeyMode && it.address != null) {
                    directBleMac = it.address;
                    prefs().edit().putString("directBleMac", directBleMac).apply();
                }
                dlg.dismiss();
                pageSettings.setVisibility(View.GONE);
                connectMac(it.address);
            }
        });

        TextView btnClose = makeGrayPillButton("关闭");
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ble.stopScan();
                dlg.dismiss();
            }
        });
        root.addView(btnClose);

        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                ble.stopScan();
                scanDialog = null;
                scanAdapter = null;
                dlgScanBtn = null;
                dlgScanHint = null;
            }
        });

        styleDarkDialogWindow(dlg);
        dlg.show();

        // 打开后自动开始扫描
        if (ble.isEnabled() && hasAllPermissions()) {
            ble.startScan();
        } else if (!hasAllPermissions()) {
            pendingScanAfterPerm = true;
            requestPermissions();
        }
    }

    private void showDiagnosticsDialog() {
        LinearLayout root = createDarkSheetContainer();
        root.addView(makeDialogTitle("通信日志与诊断"));

        ScrollView sv = new ScrollView(this);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320));
        svLp.topMargin = dp(10);
        svLp.bottomMargin = dp(14);

        dlgDiagLog = new TextView(this);
        dlgDiagLog.setTextColor(0xFFC8D2DC);
        dlgDiagLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        dlgDiagLog.setTypeface(Typeface.MONOSPACE);
        String allLogs = combinedDiagnosticLogs();
        dlgDiagLog.setText(allLogs.length() > 0 ? allLogs : "暂无日志");
        sv.addView(dlgDiagLog);
        root.addView(sv, svLp);

        final AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setView(root)
                .create();

        LinearLayout btnRow = makeSheetButtonRow("复制日志", "复制设备信息",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        copyText("blebulb_log", combinedDiagnosticLogs(), "通信日志已复制");
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (selectedIndex >= 0 && selectedIndex < cloudDetails.size()) {
                            copyText("device_info", redactSecretFields(cloudDetails.get(selectedIndex)), "设备信息已复制（已脱敏）");
                        } else {
                            Toast.makeText(MainActivity.this, "尚无设备信息", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
        root.addView(btnRow, marginBottomLp(8));

        TextView btnClose = makeGrayPillButton("关闭");
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
            }
        });
        root.addView(btnClose);

        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                dlgDiagLog = null;
            }
        });
        styleDarkDialogWindow(dlg);
        dlg.show();
    }

    private String combinedDiagnosticLogs() {
        String mainLog;
        synchronized (traceBuf) {
            mainLog = traceBuf.toString();
        }
        String awayLog = AwaySettings.dumpLogs();
        if (awayLog.isEmpty()) return mainLog;
        if (mainLog.isEmpty()) return "--- 离家后台服务日志 ---\n" + awayLog;
        return mainLog + "\n--- 离家后台服务日志 ---\n" + awayLog;
    }

    private String redactSecretFields(String rawJson) {
        try {
            JSONObject obj = new JSONObject(rawJson);
            JSONObject qd = obj.optJSONObject("query_dev");
            if (qd != null && qd.has("gatt_ltmk")) {
                qd.put("gatt_ltmk", "***REDACTED***");
            }
            return obj.toString(2);
        } catch (Exception e) {
            return rawJson;
        }
    }

    private void copyText(String label, String text, String toastMsg) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, text));
                Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
            }
        } catch (Exception ignore) {
        }
    }

    // ------------------------------------------------------------------
    // GitHub Releases 自动更新（检查 / 流式下载 / SHA-256 校验 / 原生安装）
    // ------------------------------------------------------------------

    private void checkForUpdates(final boolean manual) {
        if (updateChecking) {
            if (manual) {
                Toast.makeText(this, "正在检查更新，请稍候…", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        updateChecking = true;
        renderSettingsUi();
        if (manual) {
            Toast.makeText(this, "正在连接 GitHub 检查更新…", Toast.LENGTH_SHORT).show();
        }
        final String curName = AppUpdater.getCurrentVersionName(this);
        final int curCode = AppUpdater.getCurrentVersionCode(this);
        trace("checking GitHub update (manual=" + manual + ", local=v" + curName + "/" + curCode + ")");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final AppUpdater.ReleaseInfo info = AppUpdater.fetchLatestRelease(MainActivity.this);
                    final boolean newer = AppUpdater.isNewer(info, curName, curCode);
                    trace("update check ok via " + info.source + ": remote=" + info.tagName
                            + " (code=" + info.versionCode + "), newer=" + newer);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            updateChecking = false;
                            latestRelease = info;
                            renderSettingsUi();
                            if (isFinishing() || isDestroyed()) return;
                            if (newer) {
                                String ignored = AppUpdater.getIgnoredTag(MainActivity.this);
                                if (manual || !info.tagName.equals(ignored)) {
                                    showUpdateDialog(info, manual);
                                } else {
                                    trace("update " + info.tagName + " skipped (ignored by user)");
                                }
                            } else if (manual) {
                                showUpToDateDialog(curName, curCode, info);
                            }
                        }
                    });
                } catch (final Exception e) {
                    trace("update check failed: " + e.getMessage());
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            updateChecking = false;
                            renderSettingsUi();
                            if (manual && !isFinishing() && !isDestroyed()) {
                                Toast.makeText(MainActivity.this,
                                        "检查更新失败：" + e.getMessage(),
                                        Toast.LENGTH_LONG).show();
                            }
                        }
                    });
                }
            }
        });
    }

    private void showUpToDateDialog(String curName, int curCode, final AppUpdater.ReleaseInfo remote) {
        LinearLayout root = createDarkSheetContainer();
        root.addView(makeDialogTitle("已是最新版本"));

        TextView tvInfo = new TextView(this);
        tvInfo.setTextColor(0xFFB5B5B5);
        tvInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvInfo.setGravity(Gravity.CENTER);
        String msg = "当前版本：v" + curName + " (Build " + curCode + ")";
        if (remote != null && !remote.tagName.isEmpty()) {
            msg += "\nGitHub 最新版本：" + remote.tagName;
            if (remote.versionCode > 0) msg += " (Build " + remote.versionCode + ")";
            msg += "\n检测通道：" + remote.source;
        }
        tvInfo.setText(msg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        lp.bottomMargin = dp(18);
        root.addView(tvInfo, lp);

        final AlertDialog dlg = new AlertDialog.Builder(this).setView(root).create();
        LinearLayout btns = makeSheetButtonRow("访问 GitHub", "确定",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dlg.dismiss();
                        openUrlInBrowser(remote != null && !remote.htmlUrl.isEmpty()
                                ? remote.htmlUrl : AppUpdater.LATEST_WEB_URL);
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dlg.dismiss();
                    }
                });
        root.addView(btns);
        styleDarkDialogWindow(dlg);
        dlg.show();
    }

    private void showUpdateDialog(final AppUpdater.ReleaseInfo info, boolean isManual) {
        if (updateDialog != null && updateDialog.isShowing()) {
            return;
        }
        lastDownloadedApkFile = null;
        LinearLayout root = createDarkSheetContainer();
        root.addView(makeDialogTitle("发现新版本 " + (info.tagName.isEmpty() ? ("v" + info.versionName) : info.tagName)));

        String curName = AppUpdater.getCurrentVersionName(this);
        int curCode = AppUpdater.getCurrentVersionCode(this);
        StringBuilder meta = new StringBuilder();
        meta.append("v").append(curName).append(" (Build ").append(curCode).append(") → v").append(info.versionName);
        if (info.versionCode > 0) {
            meta.append(" (Build ").append(info.versionCode).append(")");
        }
        if (info.apkSize > 0) {
            meta.append(" · ").append(AppUpdater.formatSize(info.apkSize));
        }
        TextView tvMeta = new TextView(this);
        tvMeta.setText(meta.toString());
        tvMeta.setTextColor(0xFFFFBC39);
        tvMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvMeta.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = dp(6);
        metaLp.bottomMargin = dp(14);
        root.addView(tvMeta, metaLp);

        ScrollView noteScroll = new ScrollView(this);
        GradientDrawable noteBg = new GradientDrawable();
        noteBg.setColor(0xFF111111);
        noteBg.setCornerRadius(dp(12));
        noteScroll.setBackground(noteBg);
        noteScroll.setPadding(dp(14), dp(12), dp(14), dp(12));
        TextView tvNotes = new TextView(this);
        tvNotes.setText(AppUpdater.formatDisplayNotes(info.changelog));
        tvNotes.setTextColor(0xFFD8D8D8);
        tvNotes.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvNotes.setLineSpacing(dp(3), 1f);
        noteScroll.addView(tvNotes);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(136));
        noteLp.bottomMargin = dp(14);
        root.addView(noteScroll, noteLp);

        updateDialogStatusView = new TextView(this);
        updateDialogStatusView.setTextColor(0xFFAAAAAA);
        updateDialogStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        updateDialogStatusView.setGravity(Gravity.CENTER);
        updateDialogStatusView.setVisibility(View.GONE);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.bottomMargin = dp(6);
        root.addView(updateDialogStatusView, stLp);

        updateDialogProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        updateDialogProgressBar.setMax(100);
        updateDialogProgressBar.setProgress(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            updateDialogProgressBar.setProgressTintList(ColorStateList.valueOf(0xFFFFBC39));
            updateDialogProgressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF333333));
        }
        updateDialogProgressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        pbLp.bottomMargin = dp(14);
        root.addView(updateDialogProgressBar, pbLp);

        final AlertDialog dlg = new AlertDialog.Builder(this).setView(root).create();
        updateDialog = dlg;

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        updateDialogCancelBtn = makeGrayPillButton("稍后再说");
        updateDialogPrimaryBtn = makeAmberPillButton("立即更新");
        LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lpL.rightMargin = dp(10);
        LinearLayout.LayoutParams lpR = new LinearLayout.LayoutParams(0, dp(46), 1f);
        btnRow.addView(updateDialogCancelBtn, lpL);
        btnRow.addView(updateDialogPrimaryBtn, lpR);
        root.addView(btnRow);

        LinearLayout subLinks = new LinearLayout(this);
        subLinks.setOrientation(LinearLayout.HORIZONTAL);
        subLinks.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(10);

        TextView tvBrowser = new TextView(this);
        tvBrowser.setText("浏览器下载");
        tvBrowser.setTextColor(0xFF888888);
        tvBrowser.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvBrowser.setPadding(dp(12), dp(6), dp(12), dp(2));
        tvBrowser.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openUrlInBrowser(info.apkUrl != null && !info.apkUrl.isEmpty() ? info.apkUrl : info.htmlUrl);
            }
        });
        subLinks.addView(tvBrowser);

        if (!isManual && !info.tagName.isEmpty()) {
            TextView tvIgnore = new TextView(this);
            tvIgnore.setText("忽略此版本");
            tvIgnore.setTextColor(0xFF707070);
            tvIgnore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tvIgnore.setPadding(dp(12), dp(6), dp(12), dp(2));
            tvIgnore.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    AppUpdater.setIgnoredTag(MainActivity.this, info.tagName);
                    Toast.makeText(MainActivity.this, "已忽略 " + info.tagName + " 的自动弹窗提醒", Toast.LENGTH_SHORT).show();
                    dlg.dismiss();
                }
            });
            subLinks.addView(tvIgnore);
        }
        root.addView(subLinks, subLp);

        updateDialogCancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (updateDownloading && updateDownloadCancel != null) {
                    updateDownloadCancel.set(true);
                    updateDialogStatusView.setText("正在取消下载…");
                } else {
                    dlg.dismiss();
                }
            }
        });
        updateDialogPrimaryBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (updateDownloading) return;
                if (lastDownloadedApkFile != null && lastDownloadedApkFile.isFile()) {
                    triggerApkInstall(lastDownloadedApkFile);
                    return;
                }
                startUpdateDownload(info);
            }
        });

        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (updateDownloading && updateDownloadCancel != null) {
                    updateDownloadCancel.set(true);
                }
                updateDialog = null;
                updateDialogStatusView = null;
                updateDialogProgressBar = null;
                updateDialogPrimaryBtn = null;
                updateDialogCancelBtn = null;
            }
        });

        styleDarkDialogWindow(dlg);
        dlg.show();
    }

    private void startUpdateDownload(final AppUpdater.ReleaseInfo info) {
        updateDownloading = true;
        updateDownloadCancel = new AtomicBoolean(false);
        if (updateDialog != null) {
            updateDialog.setCancelable(false);
        }
        if (updateDialogPrimaryBtn != null) {
            updateDialogPrimaryBtn.setEnabled(false);
            updateDialogPrimaryBtn.setAlpha(0.55f);
            updateDialogPrimaryBtn.setText("下载中…");
        }
        if (updateDialogCancelBtn != null) {
            updateDialogCancelBtn.setText("取消下载");
        }
        if (updateDialogProgressBar != null) {
            updateDialogProgressBar.setVisibility(View.VISIBLE);
            updateDialogProgressBar.setIndeterminate(info.apkSize <= 0);
            updateDialogProgressBar.setProgress(0);
        }
        if (updateDialogStatusView != null) {
            updateDialogStatusView.setVisibility(View.VISIBLE);
            updateDialogStatusView.setText("正在连接 GitHub 下载安装包…");
        }
        trace("downloading update APK from " + info.apkUrl);
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final File apk = AppUpdater.downloadApk(
                            MainActivity.this,
                            info,
                            new AppUpdater.ProgressListener() {
                                @Override
                                public void onProgress(final long downloadedBytes, final long totalBytes) {
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (updateDialogProgressBar == null || updateDialogStatusView == null) return;
                                            if (totalBytes > 0) {
                                                int pct = (int) Math.min(100L, (downloadedBytes * 100L) / totalBytes);
                                                updateDialogProgressBar.setIndeterminate(false);
                                                updateDialogProgressBar.setProgress(pct);
                                                updateDialogStatusView.setText("正在下载 " + pct + "% ("
                                                        + AppUpdater.formatSize(downloadedBytes) + " / "
                                                        + AppUpdater.formatSize(totalBytes) + ")");
                                            } else {
                                                updateDialogProgressBar.setIndeterminate(true);
                                                updateDialogStatusView.setText("已下载 " + AppUpdater.formatSize(downloadedBytes));
                                            }
                                        }
                                    });
                                }
                            },
                            updateDownloadCancel);
                    trace("update APK downloaded & verified: " + apk.getAbsolutePath() + " (" + apk.length() + " B)");
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            updateDownloading = false;
                            lastDownloadedApkFile = apk;
                            if (updateDialog != null) updateDialog.setCancelable(true);
                            if (updateDialogCancelBtn != null) updateDialogCancelBtn.setText("关闭");
                            if (updateDialogProgressBar != null) {
                                updateDialogProgressBar.setIndeterminate(false);
                                updateDialogProgressBar.setProgress(100);
                            }
                            if (updateDialogStatusView != null) {
                                updateDialogStatusView.setText("下载与校验完成，正在调起系统安装…");
                            }
                            if (updateDialogPrimaryBtn != null) {
                                updateDialogPrimaryBtn.setEnabled(true);
                                updateDialogPrimaryBtn.setAlpha(1f);
                                updateDialogPrimaryBtn.setText("安装更新");
                            }
                            triggerApkInstall(apk);
                        }
                    });
                } catch (final Exception e) {
                    trace("update download failed: " + e.getMessage());
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            updateDownloading = false;
                            if (updateDialog != null) updateDialog.setCancelable(true);
                            if (updateDialogCancelBtn != null) updateDialogCancelBtn.setText("关闭");
                            if (updateDialogProgressBar != null) updateDialogProgressBar.setIndeterminate(false);
                            if (updateDialogStatusView != null) {
                                updateDialogStatusView.setVisibility(View.VISIBLE);
                                updateDialogStatusView.setText("下载失败：" + e.getMessage());
                            }
                            if (updateDialogPrimaryBtn != null) {
                                updateDialogPrimaryBtn.setEnabled(true);
                                updateDialogPrimaryBtn.setAlpha(1f);
                                updateDialogPrimaryBtn.setText("重试下载");
                            }
                        }
                    });
                }
            }
        });
    }

    private void triggerApkInstall(final File apkFile) {
        if (isFinishing() || isDestroyed()) return;
        if (!AppUpdater.canRequestPackageInstalls(this)) {
            pendingInstallPermApkFile = apkFile;
            if (updateDialogStatusView != null) {
                updateDialogStatusView.setVisibility(View.VISIBLE);
                updateDialogStatusView.setText("请先开启“安装未知应用”权限，授权后将自动继续安装");
            }
            Toast.makeText(this, "请允许“灯泡”安装未知应用，返回后将自动继续更新", Toast.LENGTH_LONG).show();
            try {
                startActivityForResult(AppUpdater.buildUnknownSourcesIntent(this), REQ_INSTALL_PERM);
            } catch (Exception e) {
                trace("open unknown sources settings failed: " + e);
                Toast.makeText(this, "无法跳转权限页，请手动在系统设置中开启安装未知应用权限", Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (updateDialogStatusView != null) {
            updateDialogStatusView.setVisibility(View.VISIBLE);
            updateDialogStatusView.setText("正在打开系统安装器…");
        }
        try {
            AppUpdater.installApk(this, apkFile);
            trace("System installer opened for " + apkFile.getName());
        } catch (final Exception e) {
            trace("installApk failed: " + e);
            if (updateDialogStatusView != null) {
                updateDialogStatusView.setText("无法打开系统安装器：" + e.getMessage() + "。请检查“安装未知应用”权限后重试，或使用浏览器下载。");
            }
            Toast.makeText(this, "安装失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void openUrlInBrowser(String url) {
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(it);
        } catch (Exception e) {
            copyText("url", url, "无法打开浏览器，已复制链接到剪贴板");
        }
    }

    // ------------------------------------------------------------------
    // 暗色弹窗 UI 工具方法
    // ------------------------------------------------------------------

    private LinearLayout createDarkSheetContainer() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(20), dp(20), dp(20));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF191919);
        bg.setCornerRadius(dp(20));
        root.setBackground(bg);
        return root;
    }

    private void styleDarkDialogWindow(AlertDialog dlg) {
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }
    }

    private TextView makeDialogTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFF2F2F2);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private EditText makeDarkEditText(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(0xFF707070);
        et.setTextColor(0xFFF2F2F2);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setBackgroundResource(R.drawable.bg_input_dark);
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        return et;
    }

    private TextView makeAmberPillButton(String label) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(0xFFE0862B);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(R.drawable.bg_mi_pill_btn);
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        return b;
    }

    private TextView makeGrayPillButton(String label) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(0xFFCCCCCC);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(R.drawable.bg_mi_pill_btn);
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        return b;
    }

    private LinearLayout makeSheetButtonRow(String leftLabel, String rightLabel,
                                            View.OnClickListener onLeft, View.OnClickListener onRight) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView bL = makeGrayPillButton(leftLabel);
        bL.setOnClickListener(onLeft);
        TextView bR = makeAmberPillButton(rightLabel);
        bR.setOnClickListener(onRight);
        LinearLayout.LayoutParams lpL = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lpL.rightMargin = dp(10);
        LinearLayout.LayoutParams lpR = new LinearLayout.LayoutParams(0, dp(46), 1f);
        row.addView(bL, lpL);
        row.addView(bR, lpR);
        return row;
    }

    private LinearLayout.LayoutParams marginBottomLp(int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(dpVal);
        return lp;
    }

    // ------------------------------------------------------------------
    // 权限管理
    // ------------------------------------------------------------------

    private String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
    }

    private boolean hasAllPermissions() {
        for (String p : requiredPermissions()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void requestPermissions() {
        requestPermissions(requiredPermissions(), REQ_PERM);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERM) return;
        if (hasAllPermissions()) {
            if (!ble.isEnabled()) {
                connState = CONN_BLE_OFF;
                renderMainUi(false);
                Toast.makeText(this, R.string.ble_off, Toast.LENGTH_LONG).show();
                return;
            }
            if (pendingScanAfterPerm) {
                pendingScanAfterPerm = false;
                ble.startScan();
            } else if (pendingAutoConnect) {
                pendingAutoConnect = false;
                reconcileAwayOnForeground(true);
            }
        } else {
            pendingAutoConnect = false;
            pendingScanAfterPerm = false;
            Toast.makeText(this, R.string.need_permission, Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------
    // 连接与 FE95 / mi.miot.ble / YGLC 控制通道
    // ------------------------------------------------------------------

    private void setupMeshBridge() {
        ble.setMeshBridge(new BleBulbManager.MeshBridge() {
            @Override
            public void onMeshGattConnected(android.bluetooth.BluetoothGatt g) {
                node.bindGatt(g, MainActivity.this);
            }

            @Override
            public void onMeshServicesDiscovered(android.bluetooth.BluetoothGatt g, int status) {
                if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) {
                    trace("discoverServices failed status=" + status);
                    onBleDisconnectedUi();
                    return;
                }
                if (g.getService(GattProxyClient.SVC_PROXY) != null) {
                    fe95Mode = false;
                    node.onServicesDiscovered(g);
                    return;
                }
                if (g.getService(Fe95MiotClient.SVC_FE95) != null) {
                    startFe95(g);
                    return;
                }
                trace("device has neither 0x1828 nor FE95");
                onBleDisconnectedUi();
            }

            @Override
            public void onMeshCharacteristicChanged(android.bluetooth.BluetoothGatt g, android.bluetooth.BluetoothGattCharacteristic c) {
                if (fe95Mode && fe95 != null) {
                    fe95.onCharacteristicChanged(g, c, null);
                } else {
                    node.onCharacteristicChanged(g, c);
                }
            }

            @Override
            public void onMeshDescriptorWrite(android.bluetooth.BluetoothGatt g, android.bluetooth.BluetoothGattDescriptor d, int status) {
                if (fe95Mode && fe95 != null) {
                    fe95.onDescriptorWrite(status);
                } else if (!fe95Mode) {
                    node.onDescriptorWrite(g, d, status);
                }
            }

            @Override
            public void onMeshCharacteristicWrite(android.bluetooth.BluetoothGatt g, android.bluetooth.BluetoothGattCharacteristic c, int status) {
                if (fe95Mode && fe95 != null) {
                    fe95.onCharacteristicWrite(status);
                }
            }

            @Override
            public void onMeshMtuChanged(android.bluetooth.BluetoothGatt g, int mtu, int status) {
                if (fe95Mode && fe95 != null) {
                    fe95.onMtuChanged(mtu, status);
                } else {
                    trace("MTU changed " + mtu + " status=" + status);
                }
            }

            @Override
            public void onMeshDisconnected() {
                if (ladderAdvancing) return;
                if (connPolicy.isActive() && connState == CONN_CONNECTING && !miotBleReady) {
                    trace("connect ladder: gatt dropped on attempt " + connPolicy.attempt());
                    advanceLadder("gatt-dropped");
                    return;
                }
                resetBleSession();
                onBleDisconnectedUi();
            }
        });
    }

    private void resetBleSession() {
        fe95Mode = false;
        miotLogin = null;
        specSessionGen++;
        bleSessionGen++;
        miotBleReady = false;
        bleCmdQueue.clear();
        bleCmdCooling = false;
        queuedSetOn = false;
        queuedSetBr = false;
        queuedSetCt = false;
        specReady = false;
        pendingSets.clear();
        ctl = null;
        if (fe95 != null) {
            fe95.onDisconnected();
            fe95 = null;
        }
        if (awayTimer != null) awayTimer.connected(false);
        if (node != null) node.onDisconnected();
        main.removeCallbacks(connectTimeoutTask);
        main.removeCallbacks(delayPollTask);
    }

    private void onBleDisconnectedUi() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                main.removeCallbacks(connectTimeoutTask);
                main.removeCallbacks(delayPollTask);
                main.removeCallbacks(awayAutoReconnectTask);
                if (!meshKeysReady || currentLtmk.isEmpty()) {
                    connState = CONN_NEED_LOGIN;
                } else if (!ble.isEnabled()) {
                    connState = CONN_BLE_OFF;
                } else {
                    connState = CONN_DISCONNECTED;
                }
                renderMainUi(false);
                renderSettingsUi();
                if (foregroundVisible && connState == CONN_DISCONNECTED && AwaySettings.hasWork(MainActivity.this)
                        && AwaySettings.OWNER_ACTIVITY.equals(AwaySettings.owner(MainActivity.this))) {
                    main.postDelayed(awayAutoReconnectTask, 600L);
                }
            }
        });
    }

    private void connectSelectedBulb() {
        String owner = AwaySettings.owner(this);
        if (AwaySettings.OWNER_SERVICE.equals(owner) || AwaySettings.OWNER_PENDING.equals(owner)) {
            if (AwayMonitorService.isRunning()) {
                requestActivityTakeover();
                return;
            }
            AwaySettings.owner(this, AwaySettings.hasWork(this)
                    ? AwaySettings.OWNER_ACTIVITY : AwaySettings.OWNER_NONE);
        }
        if (!meshKeysReady || currentLtmk.isEmpty()) {
            connState = CONN_NEED_LOGIN;
            renderMainUi(false);
            Toast.makeText(this, R.string.need_login_first, Toast.LENGTH_SHORT).show();
            showLoginDialog();
            return;
        }
        if (!ble.isEnabled()) {
            connState = CONN_BLE_OFF;
            renderMainUi(false);
            Toast.makeText(this, R.string.ble_off, Toast.LENGTH_LONG).show();
            return;
        }
        if (!hasAllPermissions()) {
            pendingAutoConnect = true;
            requestPermissions();
            return;
        }
        String mac = selectedDeviceMac();
        if (AwaySettings.enabled(this) && (!AwaySettings.matches(this, mac)
                || !AwaySettings.key(this).equalsIgnoreCase(currentLtmk))) {
            Toast.makeText(this, "离家关灯已绑定固定灯泡；请先关闭该功能并确认取消，再切换设备或密钥", Toast.LENGTH_LONG).show();
            return;
        }
        if (mac.isEmpty()) {
            if (localKeyMode) {
                Toast.makeText(this, "请扫描并选择灯泡蓝牙设备", Toast.LENGTH_SHORT).show();
                showBleScanDialog();
                return;
            }
            connState = CONN_DISCONNECTED;
            renderMainUi(false);
            renderSettingsUi();
            Toast.makeText(this, "尚未选择蓝牙灯泡，请先在设置中拉取云端设备", Toast.LENGTH_SHORT).show();
            return;
        }
        connectMac(mac);
    }

    private void connectMac(String mac) {
        connState = CONN_CONNECTING;
        renderMainUi(false);
        renderSettingsUi();
        main.removeCallbacks(connectTimeoutTask);
        // 连接阶梯：直连(3.5s) -> 定向扫描(1.2s) -> 带缓存刷新重连(7s)，最坏 11.7s。
        ConnectionPolicy.Action first = connPolicy.start(mac);
        if (first == ConnectionPolicy.Action.CONNECT_DIRECT) {
            trace("connect ladder: attempt 1 direct " + connPolicy.mac());
            armConnectTimeout(connPolicy.attemptTimeoutMs());
            ble.connect(connPolicy.mac());
            return;
        }
        trace("connect ladder: invalid mac, direct connect fallback");
        armConnectTimeout(CONNECT_TIMEOUT_MS);
        ble.connect(mac);
    }

    /** 按当前尝试装好这一次的超时计时器。 */
    private void armConnectTimeout(long timeoutMs) {
        main.removeCallbacks(connectTimeoutTask);
        main.postDelayed(connectTimeoutTask, timeoutMs);
    }

    /**
     * 阶梯推进：当前尝试失败后决定下一步。
     *
     * @param reason 失败原因，仅用于日志
     */
    private void advanceLadder(String reason) {
        if (ladderAdvancing) return;
        ladderAdvancing = true;
        try {
            main.removeCallbacks(connectTimeoutTask);
            ConnectionPolicy.Action next = connPolicy.onAttemptFailed();
            if (next == ConnectionPolicy.Action.SCAN_TARGETED) {
                final String target = connPolicy.mac();
                trace("connect ladder: " + reason + ", targeted scan " + target);
                ble.disconnect();
                resetBleSession();
                final int gen = bleSessionGen;
                ble.startTargetedScan(target, ConnectionPolicy.SCAN_TIMEOUT_MS,
                        new BleBulbManager.TargetedScanCallback() {
                            @Override
                            public void onFound(android.bluetooth.BluetoothDevice device, int rssi) {
                                main.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (gen != bleSessionGen) return;
                                        trace("connect ladder: scan hit");
                                        startRecoverConnect(connPolicy.onScanFound());
                                    }
                                });
                            }

                            @Override
                            public void onFallback(final String why) {
                                main.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (gen != bleSessionGen) return;
                                        trace("connect ladder: scan miss (" + why + ")");
                                        startRecoverConnect(connPolicy.onScanMissed());
                                    }
                                });
                            }
                        });
                return;
            }
            if (next == ConnectionPolicy.Action.GIVE_UP) {
                trace("connect ladder: give up after " + reason);
                ble.disconnect();
                resetBleSession();
                onBleDisconnectedUi();
                return;
            }
            connPolicy.cancel();
            trace("connect ladder: no action for " + reason);
        } finally {
            ladderAdvancing = false;
        }
    }

    /** 阶梯第二步：带 GATT 服务缓存刷新的重连。 */
    private void startRecoverConnect(ConnectionPolicy.Action action) {
        if (action != ConnectionPolicy.Action.CONNECT_REFRESH) {
            connPolicy.cancel();
            onBleDisconnectedUi();
            return;
        }
        String target = connPolicy.mac();
        trace("connect ladder: attempt 2 refresh " + target);
        connState = CONN_CONNECTING;
        armConnectTimeout(connPolicy.attemptTimeoutMs());
        ble.connect(target, true);
    }

    private void startFe95(android.bluetooth.BluetoothGatt g) {
        fe95Mode = true;
        trace("FE95 detected, starting miot-mesh-login");
        fe95 = new Fe95MiotClient(new Fe95MiotClient.Callback() {
            @Override
            public void onFe95Ready() {
                trace("FE95 CCCD ready, starting ECDH+LTMK handshake");
                try {
                    miotLogin = new MiotMeshLogin(new MiotMeshLogin.Listener() {
                        @Override
                        public void onLog(String line) {
                            trace(line);
                        }

                        @Override
                        public void onLoginComplete(final byte[] sessionKey) {
                            if (sessionKey != null && sessionKey.length == 64) {
                                ctl = new MiotMeshControl(sessionKey);
                                specReady = false;
                                miotBleReady = false;
                                bleSessionGen++;
                                bleCmdQueue.clear();
                                bleCmdCooling = false;
                                queuedSetOn = false;
                                queuedSetBr = false;
                                queuedSetCt = false;
                                pendingSets.clear();
                                devOn = -1;
                                devBrightness = -1;
                                devColorTempK = -1;
                                trace("ctl ready, hasMiotBle=" + (fe95 != null && fe95.hasMiotBle()));
                            } else {
                                trace("ctl NOT ready: bad session key");
                                onBleDisconnectedUi();
                                return;
                            }
                            if (fe95 != null && fe95.hasMiotBle()) {
                                trace("subscribing mi.miot.ble 0102 notify");
                                fe95.subscribeMiotBle();
                            } else {
                                final int gen = ++specSessionGen;
                                f0Attempts = 0;
                                main.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (gen != specSessionGen || specReady || ctl == null || fe95 == null) return;
                                        f0Attempts++;
                                        sendSpecPlain(ctl.buildProtocolExchangeFrame(), "F0#" + f0Attempts);
                                        if (f0Attempts < 3) main.postDelayed(this, 1000L);
                                    }
                                }, 150L);
                            }
                        }

                        @Override
                        public void onLoginFailed(String err) {
                            trace("miot-mesh-login error: " + err);
                            onBleDisconnectedUi();
                        }
                    });
                    if (currentLtmk != null && currentLtmk.length() == 64) {
                        miotLogin.setLtmk(MiotMeshLogin.hexBytes(currentLtmk));
                    } else {
                        trace("missing 64-hex gatt_ltmk");
                        onBleDisconnectedUi();
                        return;
                    }
                    byte[] first = miotLogin.start();
                    fe95.write10(first);
                } catch (Exception e) {
                    trace("handshake start failed: " + e);
                    onBleDisconnectedUi();
                }
            }

            @Override
            public void onFe95Notify(byte[] data, boolean from0010) {
                final MiotMeshLogin login = miotLogin;
                final Fe95MiotClient client = fe95;
                if (login == null || client == null || data == null) return;
                List<byte[]> writes = login.notify(from0010, data);
                if (writes != null) {
                    for (byte[] w : writes) {
                        if (w.length == 4 && (w[0] == 0x50 || (w[0] & 0xFF) == 0xA4)) client.write10(w);
                        else client.write16(w);
                        if (w.length == 6 && w[0] == 0 && w[1] == 0 && w[2] == 0 && w[3] == 3) {
                            scheduleFlowAckRetry(login, client);
                        }
                    }
                    for (byte[] w : writes) {
                        if (w.length == 4 && w[0] == 0x50) {
                            main.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    if (isCurrentHandshake(login, client)
                                            && login.isWaitingForInitialResponse()) {
                                        List<byte[]> t = login.onTimeout();
                                        for (byte[] tw : t) {
                                            client.write16(tw);
                                            if (tw.length == 6 && tw[0] == 0 && tw[1] == 0
                                                    && tw[2] == 0 && tw[3] == 3) scheduleFlowAckRetry(login, client);
                                        }
                                    }
                                }
                            }, com.blebulb.app.ble.ConnectionSpeedPolicy.LOGIN_FLOW_RETRY_MS);
                            break;
                        }
                    }
                }
            }

            @Override
            public void onFe95Error(String msg) {
                trace("FE95 error: " + msg);
            }

            @Override
            public void onFe95Log(String line) {
                trace(line);
            }

            @Override
            public void onMiotBleReady() {
                if (ctl == null) return;
                miotBleReady = true;
                connPolicy.onConnected();
                trace("mi.miot.ble ready, querying all YGLC states");
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        main.removeCallbacks(connectTimeoutTask);
                        main.removeCallbacks(awayAutoReconnectTask);
                        connState = CONN_CONNECTED;
                        renderMainUi(true);
                        renderSettingsUi();
                        if (awayTimer != null && AwaySettings.hasWork(MainActivity.this)
                                && AwaySettings.OWNER_ACTIVITY.equals(AwaySettings.owner(MainActivity.this))
                                && AwaySettings.matches(MainActivity.this, selectedDeviceMac())
                                && AwaySettings.key(MainActivity.this).equalsIgnoreCase(currentLtmk)) {
                            awayTimer.configure(AwaySettings.enabled(MainActivity.this),
                                    AwaySettings.cancelling(MainActivity.this), AwaySettings.minutes(MainActivity.this));
                            awayTimer.connected(true);
                            awayTimer.tick(android.os.SystemClock.elapsedRealtime());
                        }
                        dispatchWidgetPower();
                        requestAllYglcState();
                    }
                });
            }

            @Override
            public void onMiotBleNotify(byte[] data) {
                onYglcNotify(data);
            }

            @Override
            public void onMiotBleWriteDispatched(String tag) {
                if (awayTimer != null) awayTimer.dispatched(tag, android.os.SystemClock.elapsedRealtime());
            }

            @Override
            public void onMiotSpecNotify(byte[] data) {
                onSpecNotify(data);
            }
        });
        fe95.onServicesDiscovered(g);
    }

    private boolean isCurrentHandshake(MiotMeshLogin login, Fe95MiotClient client) {
        return activityReady && connState == CONN_CONNECTING && !miotBleReady
                && login != null && client != null && login == miotLogin && client == fe95;
    }

    private void scheduleFlowAckRetry(final MiotMeshLogin login, final Fe95MiotClient client) {
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isCurrentHandshake(login, client)) return;
                List<byte[]> retry = login.onTimeout();
                if (retry.isEmpty() && login.isWaitingForFlowAck()) {
                    trace("FlowPacket ACK timeout after two retries; closing this BLE attempt");
                    main.removeCallbacks(connectTimeoutTask);
                    if (ble != null) ble.disconnect();
                    resetBleSession();
                    onBleDisconnectedUi();
                    return;
                }
                for (byte[] frame : retry) {
                    client.write16(frame);
                    scheduleFlowAckRetry(login, client);
                }
            }
        }, com.blebulb.app.ble.ConnectionSpeedPolicy.FLOW_ACK_RETRY_MS);
    }

    private boolean bleDirectReady() {
        return ctl != null && fe95 != null && fe95.hasMiotBle() && miotBleReady;
    }

    private boolean ensureConnectedOrHint() {
        if (bleDirectReady() || (ctl != null && specReady) || cloudReady()) return true;
        if (connState == CONN_NEED_LOGIN) {
            Toast.makeText(this, R.string.need_login_first, Toast.LENGTH_SHORT).show();
            showLoginDialog();
        } else if (connState == CONN_CONNECTING) {
            Toast.makeText(this, "灯泡正在连接中，请稍候…", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "灯泡未连接，正在重新连接…", Toast.LENGTH_SHORT).show();
            connectSelectedBulb();
        }
        return false;
    }

    private void enqueueBleCmd(final String key, final byte[] plain, final String what) {
        if (plain == null || !bleDirectReady()) return;
        if ("set:2:1".equals(key)) queuedSetOn = true;
        else if ("set:2:2".equals(key)) queuedSetBr = true;
        else if ("set:2:3".equals(key)) queuedSetCt = true;
        Runnable enqueue = new Runnable() {
            @Override
            public void run() {
                if (!bleDirectReady()) {
                    if ("set:2:1".equals(key)) queuedSetOn = false;
                    else if ("set:2:2".equals(key)) queuedSetBr = false;
                    else if ("set:2:3".equals(key)) queuedSetCt = false;
                    return;
                }
                Iterator<BleCmd> it = bleCmdQueue.iterator();
                while (it.hasNext()) {
                    if (key.equals(it.next().key)) it.remove();
                }
                bleCmdQueue.addLast(new BleCmd(key, plain, what));
                pumpBleCmd(bleSessionGen);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) enqueue.run();
        else main.post(enqueue);
    }

    private void pumpBleCmd(final int gen) {
        if (gen != bleSessionGen || bleCmdCooling || !bleDirectReady()) return;
        BleCmd cmd = bleCmdQueue.pollFirst();
        if (cmd == null) return;
        if ("set:2:1".equals(cmd.key)) queuedSetOn = false;
        else if ("set:2:2".equals(cmd.key)) queuedSetBr = false;
        else if ("set:2:3".equals(cmd.key)) queuedSetCt = false;
        byte[] enc = ctl.buildEncryptedFrame(cmd.plain);
        trace("ble tx " + cmd.what + " plain=" + MiotMeshControl.hex(cmd.plain));
        fe95.writeMiotBle(enc, cmd.key);
        bleCmdCooling = true;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (gen != bleSessionGen) return;
                bleCmdCooling = false;
                pumpBleCmd(gen);
            }
        }, com.blebulb.app.ble.ConnectionSpeedPolicy.BLE_CMD_GAP_MS);
    }

    /** 蓝牙直连就绪后读取灯泡全量状态：开关 / 亮度 / 色温 / 延时关灯 / 凌动开关 / 默认状态 */
    private void requestAllYglcState() {
        if (!bleDirectReady()) return;
        enqueueBleCmd("get:2:1", ctl.buildYglcGetOn(), "读取开关");
        enqueueBleCmd("get:2:2", ctl.buildYglcGetBrightness(), "读取亮度");
        enqueueBleCmd("get:2:3", ctl.buildYglcGetColorTemp(), "读取色温");
        enqueueBleCmd("get:3:3", ctl.buildYglcGetDelayOff(), "读取延时关灯");
        enqueueBleCmd("get:3:5", ctl.buildYglcGetSmartSwitch(), "读取凌动开关");
        enqueueBleCmd("get:3:11", ctl.buildYglcGetPowerup(), "读取默认状态");
    }

    private void sendPowerCommand(boolean on) {
        if (bleDirectReady() && awayTimer != null && AwaySettings.enabled(this)
                && AwaySettings.OWNER_ACTIVITY.equals(AwaySettings.owner(this))
                && AwaySettings.matches(this, selectedDeviceMac())
                && awayTimer.requestPower(on, android.os.SystemClock.elapsedRealtime())) return;
        isOn = on;
        devOn = on ? 1 : 0;
        renderMainUi(true);
        if (bleDirectReady()) {
            enqueueBleCmd("set:2:1", ctl.buildYglcSetOn(on), on ? "开灯" : "关灯");
            return;
        }
        if (ctl != null && specReady) {
            sendMiotFrame(ctl.setOn(on), on ? "开灯" : "关灯");
            return;
        }
        if (cloudReady()) {
            cloudSetProp(2, 1, Boolean.valueOf(on), on ? "开灯" : "关灯");
        }
    }

    private void sendBrightnessCommand(int pct) {
        if (bleDirectReady()) {
            enqueueBleCmd("set:2:2", ctl.buildYglcSetBrightness(pct), "亮度=" + pct + "%");
            return;
        }
        if (ctl != null && specReady) {
            int raw = Math.max(1, (pct * 65535 + 99) / 100);
            sendMiotFrame(ctl.setBrightness(raw), "亮度=" + pct + "%");
            return;
        }
        if (cloudReady()) {
            int raw = Math.max(1, (pct * 65535 + 99) / 100);
            cloudSetProp(2, 2, raw, "亮度=" + pct + "%");
        }
    }

    private void sendColorTempCommand(int kelvin) {
        if (bleDirectReady()) {
            enqueueBleCmd("set:2:3", ctl.buildYglcSetColorTemp(kelvin), "色温=" + kelvin + "K");
            return;
        }
        if (ctl != null && specReady) {
            sendMiotFrame(ctl.setColorTemp(kelvin), "色温=" + kelvin + "K");
            return;
        }
        if (cloudReady()) {
            cloudSetProp(2, 3, kelvin, "色温=" + kelvin + "K");
        }
    }

    private void onYglcNotify(byte[] data) {
        if (ctl == null || data == null || data.length < 6) return;
        try {
            byte[] dec = ctl.decryptMiotFrame(data);
            if (dec == null) {
                trace("ble rx decrypt failed len=" + data.length);
                return;
            }
            String hex = MiotMeshControl.hex(dec);
            trace("ble rx plain=" + hex);
            final MiotMeshControl.YglcState st = MiotMeshControl.parseYglcNotify(dec);
            if (st == null) {
                trace("ble rx unrecognized=" + hex);
                return;
            }
            if (st.siid == 2 && st.piid == 1) {
                if (!queuedSetOn) {
                    devOn = st.value;
                    isOn = (st.value == 1);
                }
            } else if (st.siid == 2 && st.piid == 2) {
                if (!draggingBrightness && !queuedSetBr) {
                    devBrightness = st.value;
                    if (devBrightness >= 1 && devBrightness <= 100) {
                        brightness = devBrightness;
                    }
                }
            } else if (st.siid == 2 && st.piid == 3) {
                if (!draggingTemp && !queuedSetCt) {
                    devColorTempK = st.value;
                    if (devColorTempK >= 2700 && devColorTempK <= 6500) {
                        colorTempK = devColorTempK;
                    }
                }
            } else if (st.siid == 3 && st.piid == 3) {
                devDelayOffMin = st.value;
                main.removeCallbacks(delayPollTask);
                if (devDelayOffMin > 0) {
                    main.postDelayed(delayPollTask, 15000L);
                }
            } else if (st.siid == 3 && st.piid == 5) {
                devSmartSwitch = st.value;
            } else if (st.siid == 3 && st.piid == 11) {
                devPowerupKnown = true;
                devInitPowerOn = st.initPowerOn;
                devSaveLastState = st.saveLastState;
            }
            trace("state " + st.name + " siid=" + st.siid + " piid=" + st.piid + " val=" + st.value);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (awayTimer != null) {
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (st.siid == 2 && st.piid == 1) awayTimer.power(st.value, now);
                        else if (st.siid == 3 && st.piid == 3) awayTimer.timer(st.value, now);
                    }
                    renderMainUi(true);
                    renderSettingsUi();
                    if (overlayCtSheet.getVisibility() == View.VISIBLE && editingPresetIndex < 0 && !draggingTemp
                            && st.siid == 2 && st.piid == 3 && devColorTempK >= 2700 && devColorTempK <= 6500) {
                        ctPad.setKelvin(devColorTempK);
                        tvSheetCtSub.setText(getString(R.string.color_temp_sub, devColorTempK));
                    }
                }
            });
        } catch (Exception e) {
            trace("ble rx exception: " + e);
        }
    }

    // ------------------------------------------------------------------
    // Spec v2 兼容通道（若设备走 FE95 001a/001b）
    // ------------------------------------------------------------------

    private void sendSpecPlain(byte[] plain, String what) {
        if (ctl == null || fe95 == null) return;
        byte[] enc = ctl.buildEncryptedFrame(plain);
        trace("spec tx " + what + " plain=" + MiotMeshControl.hex(plain));
        fe95.write1a(enc);
    }

    private boolean sendMiotFrame(byte[] plain, String what) {
        if (ctl == null || fe95 == null || !specReady) return false;
        int tid = (plain[2] & 0xFF) | ((plain[3] & 0xFF) << 8);
        pendingSets.put(tid, what);
        sendSpecPlain(plain, what);
        return true;
    }

    private void onSpecNotify(byte[] data) {
        if (ctl == null || data == null || data.length < 6) return;
        try {
            byte[] dec = ctl.decryptMiotFrame(data);
            if (dec == null) return;
            List<MiotMeshControl.SpecResult> list = MiotMeshControl.parseSpecFrame(dec);
            for (MiotMeshControl.SpecResult r : list) {
                if (r.op == 0xF0) {
                    if (!specReady) {
                        specReady = true;
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                main.removeCallbacks(connectTimeoutTask);
                                connState = CONN_CONNECTED;
                                renderMainUi(true);
                                renderSettingsUi();
                            }
                        });
                    }
                } else if (r.op == 0x03 || r.op == 0x04) {
                    if (r.piid == 1) { devOn = r.value; isOn = (r.value == 1); }
                    else if (r.piid == 2) { devBrightness = Math.max(1, Math.min(100, (r.value * 100 + 65435) / 65535)); }
                    else if (r.piid == 3) { devColorTempK = r.value; }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            renderMainUi(true);
                        }
                    });
                }
            }
        } catch (Exception e) {
            trace("spec rx exception: " + e);
        }
    }

    // ------------------------------------------------------------------
    // 云端 miotspec 兜底（无蓝牙直连且存在云端蓝牙网关时可用）
    // ------------------------------------------------------------------

    private String selectedDeviceMac() {
        if (localKeyMode && directBleMac != null && !directBleMac.isEmpty()) {
            return directBleMac;
        }
        if (selectedCloudMac != null && selectedCloudMac.length() == 17) return selectedCloudMac;
        if (selectedIndex >= 0 && selectedIndex < cloudDetails.size()) {
            try {
                JSONObject dump = new JSONObject(cloudDetails.get(selectedIndex));
                JSONObject dev = dump.optJSONObject("device");
                if (dev == null) dev = dump;
                String mac = dev.optString("mac", "").trim();
                if (mac.length() == 17) return mac;
            } catch (Exception ignore) {
            }
        }
        return "";
    }

    private String cloudDid() {
        if (selectedIndex >= 0 && selectedIndex < cloudDetails.size()) {
            try {
                JSONObject dump = new JSONObject(cloudDetails.get(selectedIndex));
                JSONObject dev = dump.optJSONObject("device");
                if (dev == null) dev = dump;
                selectedCloudMac = dev.optString("mac", "").trim();
                return dev.optString("did", "");
            } catch (Exception ignore) {
            }
        }
        return "";
    }

    private boolean cloudReady() {
        return session != null && !cloudDid().isEmpty();
    }

    private void cloudSetProp(final int siid, final int piid, final Object value, final String what) {
        final String did = cloudDid();
        if (session == null || did.isEmpty()) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Map<String, Object> data = new LinkedHashMap<String, Object>();
                    List<Map<String, Object>> params = new ArrayList<Map<String, Object>>();
                    Map<String, Object> p = new LinkedHashMap<String, Object>();
                    p.put("did", did);
                    p.put("siid", siid);
                    p.put("piid", piid);
                    p.put("value", value);
                    params.add(p);
                    data.put("params", params);
                    JSONObject r = cloud.callApi(session, "/v2/miotspec/prop/set", data);
                    String rs = r.toString();
                    trace("cloud set " + what + " -> " + rs.substring(0, Math.min(200, rs.length())));
                } catch (Exception e) {
                    trace("cloud set err: " + e);
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // 小米账号登录（账号密码 / 短信 OTP / 米家扫码）+ Session 持久化
    // ------------------------------------------------------------------

    private void setLoginDialogStatus(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (dlgLoginState != null) dlgLoginState.setText(text);
            }
        });
    }

    private void startPasswordLogin() {
        if (AwaySettings.hasWork(this) || AwaySettings.OWNER_PENDING.equals(AwaySettings.owner(this))) {
            Toast.makeText(this, "请先取消离家关灯并确认灯泡倒计时已清除", Toast.LENGTH_LONG).show();
            return;
        }
        if (dlgEtUser == null || dlgEtPass == null) return;
        final String user = dlgEtUser.getText().toString().trim();
        final String pass = dlgEtPass.getText().toString();
        if (user.isEmpty() || pass.isEmpty()) {
            Toast.makeText(this, "请输入小米账号和密码", Toast.LENGTH_SHORT).show();
            return;
        }
        loginSeq++;
        loggingIn = true;
        final int mySeq = loginSeq;
        setLoginDialogStatus("正在登录…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    trace("pw login start");
                    XiaomiOtpLogin.PasswordResult r = otpLogin.loginWithPassword(user, pass);
                    if (mySeq != loginSeq) return;
                    if (r.ok && r.session != null) {
                        trace("pw login ok userId=" + r.session.userId);
                        session = r.session;
                        setLoginDialogStatus("登录成功，正在拉取 Mesh 密钥…");
                        loadMeshKeysAndDevices(r.session);
                        return;
                    }
                    if (!r.notificationUrl.isEmpty()) {
                        otpNotificationUrl = r.notificationUrl;
                        otpSendCount = 0;
                        otpNextSendAt = 0L;
                        trace("pw login requires SMS OTP");
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (dlgOtpPanel != null) dlgOtpPanel.setVisibility(View.VISIBLE);
                                if (dlgLoginState != null) dlgLoginState.setText("需要短信验证码，正在发送…");
                            }
                        });
                        otpSendSms();
                        return;
                    }
                    loggingIn = false;
                    setLoginDialogStatus("登录失败：" + r.desc);
                } catch (Exception e) {
                    loggingIn = false;
                    trace("pw login err: " + e);
                    setLoginDialogStatus("登录异常：" + e.getMessage());
                }
            }
        });
    }

    private void otpSendSms() {
        if (otpNotificationUrl == null || otpNotificationUrl.isEmpty()) {
            Toast.makeText(this, "请先输入账号密码触发验证", Toast.LENGTH_SHORT).show();
            return;
        }
        long now = System.currentTimeMillis();
        if (otpSendInFlight) {
            Toast.makeText(this, "正在发送，请勿重复点击", Toast.LENGTH_SHORT).show();
            return;
        }
        if (now < otpNextSendAt) {
            long sec = (otpNextSendAt - now + 999L) / 1000L;
            setLoginDialogStatus("短信发送冷却中，请 " + sec + " 秒后重试");
            return;
        }
        final int mySeq = loginSeq;
        final int retry = otpSendCount;
        otpSendInFlight = true;
        setLoginDialogStatus("正在发送短信验证码…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    XiaomiOtpLogin.SendResult r = otpLogin.sendSmsCode(otpNotificationUrl, "", retry);
                    otpSendInFlight = false;
                    handleOtpSendResult(r, mySeq, retry);
                } catch (Exception e) {
                    otpSendInFlight = false;
                    setLoginDialogStatus("发送短信异常：" + e.getMessage());
                }
            }
        });
    }

    private void handleOtpSendResult(final XiaomiOtpLogin.SendResult r, final int mySeq, final int retry) {
        if (mySeq != loginSeq) return;
        if (r.ok) {
            otpSendCount++;
            otpNextSendAt = System.currentTimeMillis() + 60000L;
            setLoginDialogStatus("验证码已发送" + (r.maskedPhone.isEmpty() ? "" : "至 " + r.maskedPhone) + "，请查收");
        } else if (r.code == 20024) {
            otpNextSendAt = System.currentTimeMillis() + 60000L;
            setLoginDialogStatus("短信发送过于频繁，请 1 分钟后重试");
        } else if (r.code == 70022) {
            otpNextSendAt = System.currentTimeMillis() + 120000L;
            setLoginDialogStatus("短信暂未下发（70022）；会话 "
                    + (r.contextPresent ? "context正常" : "缺少context") + "、"
                    + (r.identitySessionPresent ? "identity_session正常" : "缺少identity_session") + "、"
                    + (r.ickPresent ? "ick正常" : "无ick")
                    + "。2分钟后可重试，持续失败请扫码登录");
        } else if (r.needsCaptcha) {
            setLoginDialogStatus("需要图形验证码（" + r.code + "）；会话 "
                    + (r.contextPresent ? "context正常" : "缺少context") + "、"
                    + (r.identitySessionPresent ? "identity_session正常" : "缺少identity_session") + "、"
                    + (r.ickPresent ? "ick正常" : "无ick") + "；正在加载图片…");
            requestOtpCaptcha(mySeq, retry, r.captchaUrl);
        } else {
            setLoginDialogStatus("发送失败 code=" + r.code + " " + r.desc);
        }
    }

    private void requestOtpCaptcha(final int mySeq, final int retry, final String captchaUrl) {
        if (captchaUrl == null || captchaUrl.isEmpty()) {
            setLoginDialogStatus("服务器要求图形验证码，但没有返回图片地址，请稍后重试");
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] bytes = otpLogin.fetchCaptcha(new URL(captchaUrl));
                    if (bytes == null || bytes.length == 0 || mySeq != loginSeq) {
                        setLoginDialogStatus("图形验证码加载失败，请稍后重试");
                        return;
                    }
                    final Bitmap image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (image == null || mySeq != loginSeq) {
                        setLoginDialogStatus("图形验证码解析失败，请稍后重试");
                        return;
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            showOtpCaptchaDialog(mySeq, retry, image);
                        }
                    });
                } catch (Exception e) {
                    setLoginDialogStatus("图形验证码加载异常：" + e.getMessage());
                }
            }
        });
    }

    private void showOtpCaptchaDialog(final int mySeq, final int retry, Bitmap image) {
        if (mySeq != loginSeq || isFinishing()) return;
        LinearLayout root = createDarkSheetContainer();
        root.addView(makeDialogTitle("图形验证码"));
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(image);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setBackgroundColor(0xFFFFFFFF);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120));
        ivLp.bottomMargin = dp(10);
        root.addView(iv, ivLp);
        final EditText input = makeDarkEditText("请输入图片中的验证码", InputType.TYPE_CLASS_TEXT);
        root.addView(input, marginBottomLp(4));
        final AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("图形验证码")
                .setView(root)
                .setNegativeButton("取消", null)
                .setPositiveButton("发送短信", null)
                .create();
        dlg.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface dialog) {
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        final String captcha = input.getText().toString().trim();
                        if (captcha.isEmpty()) {
                            input.setError("请输入验证码");
                            return;
                        }
                        dlg.dismiss();
                        otpSendInFlight = true;
                        setLoginDialogStatus("正在提交图形验证码并发送短信…");
                        io.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    XiaomiOtpLogin.SendResult r = otpLogin.sendSmsCode(otpNotificationUrl, captcha, retry);
                                    otpSendInFlight = false;
                                    handleOtpSendResult(r, mySeq, retry);
                                } catch (Exception e) {
                                    otpSendInFlight = false;
                                    setLoginDialogStatus("图形验证码提交异常：" + e.getMessage());
                                }
                            }
                        });
                    }
                });
            }
        });
        dlg.show();
    }

    private void otpVerify() {
        if (AwaySettings.hasWork(this) || AwaySettings.OWNER_PENDING.equals(AwaySettings.owner(this))) {
            Toast.makeText(this, "请先取消离家关灯并确认灯泡倒计时已清除", Toast.LENGTH_LONG).show();
            return;
        }
        if (dlgEtOtp == null) return;
        final String code = dlgEtOtp.getText().toString().trim();
        if (code.isEmpty()) {
            Toast.makeText(this, "请输入短信验证码", Toast.LENGTH_SHORT).show();
            return;
        }
        if (otpNotificationUrl == null || otpNotificationUrl.isEmpty()) {
            Toast.makeText(this, "请先账号密码登录触发验证", Toast.LENGTH_SHORT).show();
            return;
        }
        final int mySeq = loginSeq;
        setLoginDialogStatus("正在校验验证码…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    CloudAuth.Session s = otpLogin.verifySmsCode(otpNotificationUrl, code);
                    if (mySeq != loginSeq) return;
                    session = s;
                    setLoginDialogStatus("验证成功，正在拉取 Mesh 密钥…");
                    loadMeshKeysAndDevices(s);
                } catch (Exception e) {
                    setLoginDialogStatus("验证失败：" + e.getMessage());
                }
            }
        });
    }

    private void startQrLogin() {
        if (AwaySettings.hasWork(this) || AwaySettings.OWNER_PENDING.equals(AwaySettings.owner(this))) {
            Toast.makeText(this, "请先取消离家关灯并确认灯泡倒计时已清除", Toast.LENGTH_LONG).show();
            return;
        }
        loginSeq++;
        final int mySeq = loginSeq;
        loggingIn = true;
        setLoginDialogStatus("正在生成米家登录二维码…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject qr = cloud.initQr();
                    if (mySeq != loginSeq) return;
                    final String qrUrl = qr.optString("qr");
                    final String lp = qr.optString("lp");
                    final int timeout = qr.optInt("timeout", 300);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (dlgBtnQr != null) dlgBtnQr.setText(R.string.login_refresh);
                            if (dlgLoginState != null) dlgLoginState.setText(R.string.login_waiting);
                        }
                    });
                    if (qrUrl != null && !qrUrl.isEmpty()) {
                        loadQrImage(qrUrl, mySeq);
                    }
                    final JSONObject lpResp = cloud.waitForLogin(lp, (long) timeout * 1000L,
                            new CloudAuth.CancelCheck() {
                                @Override
                                public boolean cancelled() {
                                    return mySeq != loginSeq;
                                }
                            });
                    if (mySeq != loginSeq) return;
                    final String location = lpResp.optString("location");
                    final String userId = lpResp.optString("userId");
                    final String ssecurity = lpResp.optString("ssecurity");
                    final String serviceToken = cloud.fetchServiceToken(location);
                    final CloudAuth.Session s = new CloudAuth.Session();
                    s.userId = userId;
                    s.ssecurity = ssecurity;
                    s.serviceToken = serviceToken;
                    s.cUserId = lpResp.optString("cUserId");
                    session = s;
                    setLoginDialogStatus("扫码成功，正在拉取 Mesh 密钥…");
                    loadMeshKeysAndDevices(s);
                } catch (Exception e) {
                    if (mySeq != loginSeq) return;
                    loggingIn = false;
                    setLoginDialogStatus("扫码登录失败：" + e.getMessage());
                }
            }
        });
    }

    private void loadQrImage(final String url, final int mySeq) {
        qrPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(15000);
                    c.setInstanceFollowRedirects(true);
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)");
                    int code = c.getResponseCode();
                    InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    final Bitmap bmp = is == null ? null : BitmapFactory.decodeStream(is);
                    if (is != null) is.close();
                    c.disconnect();
                    if (mySeq != loginSeq || bmp == null) return;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (dlgIvQr != null) {
                                dlgIvQr.setImageBitmap(bmp);
                                dlgIvQr.setVisibility(View.VISIBLE);
                            }
                        }
                    });
                } catch (Exception ignore) {
                }
            }
        });
    }

    private void loadMeshKeysAndDevices(CloudAuth.Session s) {
        try {
            final CloudAuth.MeshKeys keys = cloud.fetchMeshKeys(s);
            final JSONObject devs = cloud.fetchDevices(s);

            final List<String> labels = new ArrayList<String>();
            final List<Integer> addrs = new ArrayList<Integer>();
            final List<String> details = new ArrayList<String>();
            final List<String> ltmks = new ArrayList<String>();

            JSONArray list = null;
            JSONObject result = devs.optJSONObject("result");
            if (result != null) list = result.optJSONArray("list");
            else list = devs.optJSONArray("list");

            if (list != null) {
                for (int i = 0; i < list.length() && addrs.size() < 32; i++) {
                    try {
                        JSONObject d = list.optJSONObject(i);
                        if (d == null) continue;
                        String model = d.optString("model", "");
                        String did = d.optString("did", "");
                        String urn = d.optString("urn", "");
                        boolean maybeMesh = model.contains("bulb") || model.contains("light")
                                || model.contains("mesh") || model.contains("yeelink")
                                || urn.contains(":0000c8");
                        if (!maybeMesh) continue;
                        JSONObject qd = null;
                        try {
                            qd = cloud.queryMeshDevice(s, did);
                        } catch (Exception ignore) {
                        }
                        if (qd == null) continue;
                        int addr = 0;
                        for (String k : new String[]{"pri_address", "unicast_address", "uni_address", "address", "addr"}) {
                            addr = qd.optInt(k, 0);
                            if (addr > 0) break;
                        }
                        if (addr <= 0) addr = d.optInt("pri_address", 0);
                        if (addr <= 0) continue;
                        String name = d.optString("name", model);
                        labels.add(name + " [" + model + "] 0x" + Integer.toHexString(addr));
                        addrs.add(addr);
                        JSONObject dump = new JSONObject();
                        dump.put("device", d);
                        dump.put("query_dev", qd);
                        details.add(dump.toString());
                        String ltmk = qd.optString("gatt_ltmk", "");
                        if (ltmk.length() != 64) ltmk = "";
                        ltmks.add(ltmk);
                    } catch (Exception ignore) {
                    }
                }
            }

            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    loggingIn = false;
                    cloudDetails.clear();
                    cloudDetails.addAll(details);
                    cloudLtmks.clear();
                    cloudLtmks.addAll(ltmks);
                    cloudLabels.clear();
                    cloudLabels.addAll(labels);
                    cloudAddrs.clear();
                    cloudAddrs.addAll(addrs);

                    try {
                        node.setKeys(hexBytes(keys.netKey), hexBytes(keys.appKey), keys.ivIndex);
                        meshKeysReady = true;
                        meshNetKeyIv = keys.ivIndex;
                        pendingNetKey = keys.netKey;
                        pendingAppKey = keys.appKey;
                        pendingIvIndex = keys.ivIndex;
                    } catch (Exception e) {
                        setLoginDialogStatus(getString(R.string.keys_failed, e.getMessage()));
                        return;
                    }

                    if (!cloudAddrs.isEmpty()) {
                        selectCloudDevice(0);
                    }
                    saveState();
                    renderSettingsUi();
                    if (loginDialog != null && loginDialog.isShowing()) {
                        loginDialog.dismiss();
                    }
                    Toast.makeText(MainActivity.this, "登录成功，正在直连灯泡…", Toast.LENGTH_SHORT).show();
                    pageSettings.setVisibility(View.GONE);
                    connectSelectedBulb();
                }
            });
        } catch (final Exception e) {
            loggingIn = false;
            trace("loadMeshKeysAndDevices err: " + e);
            setLoginDialogStatus("拉取密钥失败：" + e.getMessage());
        }
    }

    private void selectCloudDevice(int index) {
        if (index < 0 || index >= cloudAddrs.size()) return;
        if (AwaySettings.hasWork(this) && index != selectedIndex) {
            Toast.makeText(this, "离家关灯仍绑定原灯泡；请先确认关闭并取消原倒计时", Toast.LENGTH_LONG).show();
            return;
        }
        selectedIndex = index;
        selectedDst = cloudAddrs.get(index);
        selectedModel = index < cloudLabels.size() ? cloudLabels.get(index) : "";
        currentLtmk = index < cloudLtmks.size() ? cloudLtmks.get(index) : "";
        // 本地密钥列表只包含一个合成设备；选中真正的云端设备时，
        // 必须退出 localKeyMode，否则旧的 directBleMac 会继续抢占云端 MAC。
        String label = selectedModel == null ? "" : selectedModel;
        if (!label.contains("（本地密钥）")) {
            localKeyMode = false;
            directBleMac = "";
        }
        prefs().edit().putInt("selectedIndex", selectedIndex).apply();
        saveState();
        renderMainUi(false);
        renderSettingsUi();
    }

    /** 导入已有 gatt_ltmk；只保存 64 位密钥和设备描述，不把原始 JSON 写入日志。 */
    private void importLocalLtmk(Uri uri) {
        if (AwaySettings.hasWork(this)) {
            Toast.makeText(this, "请先关闭离家关灯并确认原灯泡倒计时已取消", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            InputStream is = getContentResolver().openInputStream(uri);
            if (is == null) throw new Exception("无法读取选择的文件");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) {
                if (bos.size() + n > 1024 * 1024) throw new Exception("密钥 JSON 文件过大");
                bos.write(buf, 0, n);
            }
            is.close();
            JSONObject root = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
            JSONObject keyObj = root.optJSONObject("query_dev");
            if (keyObj == null) keyObj = root;
            String ltmk = keyObj.optString("gatt_ltmk", "").replace(" ", "").replace(":", "");
            if (!ltmk.matches("(?i)[0-9a-f]{64}")) {
                throw new Exception("JSON 中未找到 64 位十六进制 gatt_ltmk");
            }
            ltmk = ltmk.toLowerCase(Locale.US);
            String model = root.optString("model", "BLE Mesh 灯泡");
            String did = root.optString("did", "local-bulb");

            localKeyMode = true;
            directBleMac = "";
            currentLtmk = ltmk;
            selectedIndex = 0;
            selectedDst = 0;
            selectedModel = model;
            meshKeysReady = true;
            cloudLabels.clear();
            cloudLabels.add(model + "（本地密钥）");
            cloudAddrs.clear();
            cloudAddrs.add(0);
            cloudLtmks.clear();
            cloudLtmks.add(ltmk);
            JSONObject device = new JSONObject();
            device.put("did", did);
            device.put("model", model);
            device.put("name", model);
            JSONObject query = new JSONObject();
            query.put("gatt_ltmk", ltmk);
            JSONObject detail = new JSONObject();
            detail.put("device", device);
            detail.put("query_dev", query);
            cloudDetails.clear();
            cloudDetails.add(detail.toString());
            prefs().edit().putBoolean("localKeyMode", true).putString("localLtmk", ltmk)
                    .putString("localModel", model).putString("localDid", did)
                    .putString("directBleMac", "").putInt("selectedIndex", 0).apply();
            saveState();
            if (loginDialog != null) loginDialog.dismiss();
            connState = CONN_DISCONNECTED;
            renderMainUi(false);
            renderSettingsUi();
            Toast.makeText(this, "本地密钥已导入；扫描并选择灯泡蓝牙设备", Toast.LENGTH_LONG).show();
            showBleScanDialog();
        } catch (Exception e) {
            Toast.makeText(this, "导入失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREF, MODE_PRIVATE);
    }

    private void saveState() {
        try {
            SharedPreferences.Editor e = prefs().edit();
            if (session != null) {
                e.putString("userId", session.userId);
                e.putString("ssecurity", session.ssecurity);
                e.putString("serviceToken", session.serviceToken);
                e.putString("cUserId", session.cUserId);
            }
            e.putBoolean("localKeyMode", localKeyMode);
            if (localKeyMode && currentLtmk.matches("(?i)[0-9a-f]{64}")) {
                e.putString("localLtmk", currentLtmk);
                e.putString("localModel", selectedModel == null ? "BLE Mesh 灯泡" : selectedModel);
                e.putString("localDid", cloudDid());
                e.putString("directBleMac", directBleMac == null ? "" : directBleMac);
            }
            if (pendingNetKey.length() == 32) e.putString("netKey", pendingNetKey);
            if (pendingAppKey.length() == 32) e.putString("appKey", pendingAppKey);
            e.putInt("ivIndex", pendingIvIndex);
            e.putInt("selectedIndex", selectedIndex);
            e.putString("labelsJson", new JSONArray(cloudLabels).toString());
            e.putString("addrsJson", new JSONArray(cloudAddrs).toString());
            e.putString("ltmksJson", new JSONArray(cloudLtmks).toString());
            e.putString("detailsJson", new JSONArray(cloudDetails).toString());
            e.apply();
        } catch (Exception ignore) {
        }
    }

    private boolean loadState() {
        try {
            SharedPreferences p = prefs();
            String userId = p.getString("userId", "");
            String ssecurity = p.getString("ssecurity", "");
            String serviceToken = p.getString("serviceToken", "");
            localKeyMode = p.getBoolean("localKeyMode", false);
            String localLtmk = p.getString("localLtmk", "");
            boolean hasSession = !userId.isEmpty() && !ssecurity.isEmpty()
                    && !serviceToken.isEmpty() && !serviceToken.equals("EXPIRED");
            boolean hasLocalKey = localKeyMode && localLtmk.matches("(?i)[0-9a-f]{64}");
            if (!hasLocalKey) {
                // 不完整的本地密钥不能继续携带旧蓝牙地址进入直连流程。
                localKeyMode = false;
                directBleMac = "";
            }
            if (!hasSession && !hasLocalKey) {
                return false;
            }
            if (hasSession) {
                CloudAuth.Session s = new CloudAuth.Session();
                s.userId = userId;
                s.ssecurity = ssecurity;
                s.serviceToken = serviceToken;
                s.cUserId = p.getString("cUserId", "");
                session = s;
            } else {
                session = null;
            }

            if (hasLocalKey) {
                currentLtmk = localLtmk.toLowerCase(Locale.US);
                directBleMac = p.getString("directBleMac", "");
                selectedModel = p.getString("localModel", "BLE Mesh 灯泡");
                meshKeysReady = true;
            }

            String netKey = p.getString("netKey", "");
            String appKey = p.getString("appKey", "");
            int iv = p.getInt("ivIndex", 0);
            if (netKey.length() == 32 && appKey.length() == 32) {
                node.setKeys(hexBytes(netKey), hexBytes(appKey), iv);
                meshKeysReady = true;
                meshNetKeyIv = iv;
                pendingNetKey = netKey;
                pendingAppKey = appKey;
                pendingIvIndex = iv;
            }

            JSONArray labs = new JSONArray(p.getString("labelsJson", "[]"));
            JSONArray ads = new JSONArray(p.getString("addrsJson", "[]"));
            JSONArray lt = new JSONArray(p.getString("ltmksJson", "[]"));
            JSONArray dt = new JSONArray(p.getString("detailsJson", "[]"));
            cloudLtmks.clear();
            cloudDetails.clear();
            cloudLabels.clear();
            cloudAddrs.clear();
            for (int i = 0; i < labs.length(); i++) {
                cloudLabels.add(labs.optString(i, ""));
                cloudAddrs.add(ads.optInt(i, 0));
                cloudLtmks.add(i < lt.length() ? lt.optString(i, "") : "");
                cloudDetails.add(i < dt.length() ? dt.optString(i, "") : "");
            }
            int savedIdx = p.getInt("selectedIndex", 0);
            if (!cloudAddrs.isEmpty()) {
                if (savedIdx < 0 || savedIdx >= cloudAddrs.size()) savedIdx = 0;
                selectedIndex = savedIdx;
                selectedDst = cloudAddrs.get(savedIdx);
                selectedModel = cloudLabels.get(savedIdx);
                currentLtmk = savedIdx < cloudLtmks.size() ? cloudLtmks.get(savedIdx) : "";
            }
            if (hasLocalKey) {
                // 本地导入密钥优先于旧的云端数组。否则重启时 selectedIndex
                // 会把 currentLtmk 覆盖成过期云端密钥，随后 FE95 认证失败。
                String localModel = p.getString("localModel", "BLE Mesh 灯泡");
                String localDid = p.getString("localDid", "local-bulb");
                selectedModel = localModel;
                currentLtmk = localLtmk.toLowerCase(Locale.US);
                cloudLabels.clear();
                cloudLabels.add(localModel + "（本地密钥）");
                cloudAddrs.clear();
                cloudAddrs.add(0);
                cloudLtmks.clear();
                cloudLtmks.add(currentLtmk);
                cloudDetails.clear();
                JSONObject device = new JSONObject();
                device.put("did", localDid);
                device.put("model", localModel);
                device.put("name", localModel);
                JSONObject query = new JSONObject();
                query.put("gatt_ltmk", currentLtmk);
                JSONObject detail = new JSONObject();
                detail.put("device", device);
                detail.put("query_dev", query);
                cloudDetails.add(detail.toString());
                selectedIndex = 0;
                selectedDst = 0;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] hexBytes(String s) {
        s = s.replace(" ", "").replace(":", "");
        if (s.length() % 2 != 0) throw new IllegalArgumentException("odd hex");
        byte[] r = new byte[s.length() / 2];
        for (int i = 0; i < r.length; i++) {
            r[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return r;
    }

    // ------------------------------------------------------------------
    // BleBulbManager.Listener / MeshNode.Listener
    // ------------------------------------------------------------------

    @Override
    public void onScanState(final boolean scanning) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (dlgScanBtn != null) {
                    dlgScanBtn.setText(scanning ? "停止扫描" : "开始扫描");
                }
            }
        });
    }

    @Override
    public void onDeviceFound(final BleBulbManager.DeviceInfo info) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (scanAdapter != null) {
                    scanAdapter.put(info);
                }
            }
        });
    }

    @Override
    public void onConnected(String name, String address, String svc, String tx, String rx) {
        trace("BLE GATT connected " + address);
    }

    @Override
    public void onDisconnected() {
        if (ladderAdvancing) return;
        if (connPolicy.isActive() && connState == CONN_CONNECTING && !miotBleReady) {
            trace("connect ladder: gatt disconnected on attempt " + connPolicy.attempt());
            advanceLadder("gatt-dropped");
            return;
        }
        trace("BLE GATT disconnected");
        onBleDisconnectedUi();
    }

    @Override
    public void onError(final String message) {
        trace("BLE error: " + message);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (miotBleReady) return;
                if (ladderAdvancing) return;
                if (connPolicy.isActive() && connState == CONN_CONNECTING) {
                    advanceLadder("error");
                    return;
                }
                if (connState == CONN_CONNECTING) {
                    main.removeCallbacks(connectTimeoutTask);
                    connState = ble.isEnabled() ? CONN_DISCONNECTED : CONN_BLE_OFF;
                    renderMainUi(false);
                    renderSettingsUi();
                }
            }
        });
    }

    @Override
    public void onLog(String line) {
        trace(line);
    }

    @Override
    public void onNodeState(String state, final String detail) {
        trace("MeshNode state=" + state + " " + detail);
    }

    @Override
    public void onNodeLog(String line) {
        trace(line);
    }

    @Override
    public void onIncoming(MeshStack.IncomingMessage msg) {
        android.util.Log.d("BleBulbMesh", "incoming op=0x" + Integer.toHexString(msg.opcode));
    }

    // ------------------------------------------------------------------
    // BLE 扫描设备列表适配器
    // ------------------------------------------------------------------

    private class DeviceAdapter extends ArrayAdapter<BleBulbManager.DeviceInfo> {
        private final List<BleBulbManager.DeviceInfo> items = new ArrayList<BleBulbManager.DeviceInfo>();

        DeviceAdapter() {
            super(MainActivity.this, R.layout.item_device, new ArrayList<BleBulbManager.DeviceInfo>());
        }

        void clearAll() {
            items.clear();
            notifyDataSetChanged();
        }

        void put(BleBulbManager.DeviceInfo info) {
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).address.equals(info.address)) {
                    items.set(i, info);
                    notifyDataSetChanged();
                    return;
                }
            }
            items.add(info);
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public BleBulbManager.DeviceInfo getItem(int position) {
            return items.get(position);
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = LayoutInflater.from(MainActivity.this).inflate(R.layout.item_device, parent, false);
            }
            BleBulbManager.DeviceInfo it = getItem(position);
            TextView tvName = v.findViewById(R.id.tv_name);
            TextView tvAddr = v.findViewById(R.id.tv_addr);
            TextView tvRssi = v.findViewById(R.id.tv_rssi);
            tvName.setText(it.name);
            tvAddr.setText(it.address);
            tvRssi.setText(getString(R.string.rssi, it.rssi));
            return v;
        }
    }
}
