package com.custom.mp495print;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;

@SuppressWarnings({"rawtypes", "unchecked", "deprecation"})
public class MainActivity extends AppCompatActivity {

    private static String nativeError = null;
    static {
        try {
            System.loadLibrary("mp495driver");
        } catch (Throwable t) {
            nativeError = t.toString();
        }
    }

    private static final int REQ_PICK_FILE = 1001;
    private static final int REQ_PICK_FILE2 = 1002;
    private static final int ASSETS_VERSION = 2;
    private static final Object ASSET_LOCK = new Object();
    private static final int PAGE_W = 2480;
    private static final int PAGE_H = 3508;

    private native String nativePrintPage(
            String ip, byte[] rgba, int width, int height,
            boolean blackOnly, String quality, String media, String xmlDir
    );

    private native String nativeInfo(String xmlDir);

    private native byte[] nativeTakeStream();

    private Uri selectedUri = null;
    private Bitmap previewSourceBitmap = null;
    /** Реальная ширина первой картинки в мм (по DPI файла / размеру страницы PDF), -1 если неизвестна. */
    private float previewSourceMm = -1f;
    /** Ширина последней загруженной в этом потоке картинки/страницы в мм. */
    private static final ThreadLocal<Float> LAST_MM = new ThreadLocal<>();
    /** Без полей: класть краски как при печати с полями ("Ярче"), а не экономно, как Canon. */
    private volatile boolean borderlessBoost = false;
    private Spinner spBorderlessInk;
    private TextView tvBorderlessInkLabel;
    private Uri selectedUri2 = null;
    private Bitmap previewSourceBitmap2 = null;
    private String name1 = "";
    private String name2 = "";
    private Button btnAddFile;
    private Button btnRemoveSecond;
    private int copiesCount = 1;

    private EditText etIp;
    private TextView tvFileStatus;
    private TextView tvCopiesValue;
    private TextView tvLog;
    private ImageView ivPreview;

    private Spinner spColorMode;
    private Button btnCancel;
    private String lastReport = "";
    // ОТЛАДКА: полный отчёт внизу экрана (потом убрать)
    private TextView tvReport;
    private Button btnCopyReport;
    private String lastShort = "";
    private boolean showingFull = false;
    private final Runnable hideStatus = () -> tvLog.setVisibility(View.GONE);
    private static final Object NATIVE_LOCK = new Object();

    private void setCancelActive(boolean on) {
        btnCancel.setEnabled(on);
        btnCancel.setTextColor(on ? Color.parseColor("#FF4B4B") : Color.parseColor("#777777"));
    }

    private void toast(String s) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, s, Toast.LENGTH_SHORT).show());
    }

    private String shortResult(String res) {
        if (res == null) return "";
        if (res.startsWith("OK")) return "Печать завершена";
        if (res.contains("прервана пользователем")) return "Печать прервана пользователем";
        String first = res.split("\\n")[0].replaceFirst("^(ERR|Ошибка): ?", "");
        if (first.length() > 160) first = first.substring(0, 160) + "...";
        return "Ошибка печати: " + first + "\n(долгое нажатие - подробный отчёт)";
    }
    private Spinner spOrientation;
    private Spinner spPaperSize;
    private Spinner spMediaType;
    private Spinner spQuality;
    private Spinner spPhotoFit;
    private Spinner spMargins;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SharedPreferences prefs = getSharedPreferences("mp495_prefs", Context.MODE_PRIVATE);

        int bgDark = Color.parseColor("#181818");
        int cardDark = Color.parseColor("#242424");
        int borderGray = Color.parseColor("#454545");
        int textLight = Color.parseColor("#F2F2F2");
        int textMuted = Color.parseColor("#AAAAAA");
        int accentBlue = Color.parseColor("#0078D4");

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(0, 8, 0, 64);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bgDark);
        root.setPadding(40, 48, 40, 0);

        TextView title = new TextView(this);
        title.setText("Canon MP495 Прямая Печать");
        title.setTextColor(textLight);
        title.setTextSize(22f);
        title.setTypeface(null, Typeface.BOLD);
        title.setPadding(0, 0, 0, 14);

        LinearLayout ipRow = new LinearLayout(this);
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        ipRow.setGravity(Gravity.CENTER_VERTICAL);

        etIp = new EditText(this);
        etIp.setHint("IP принтера");
        etIp.setText(prefs.getString("printer_ip", "192.168.0.107"));
        etIp.setTextColor(textLight);
        etIp.setHintTextColor(textMuted);
        etIp.setBackground(makeBox(cardDark, borderGray, 8));
        etIp.setPadding(24, 20, 24, 20);
        LinearLayout.LayoutParams lpIp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.5f);
        lpIp.setMargins(0, 0, 14, 0);
        etIp.setLayoutParams(lpIp);

        Button btnSearchPrinter = makeButton("Найти принтер", cardDark, textLight);
        btnSearchPrinter.setBackground(makeBox(cardDark, borderGray, 8));
        btnSearchPrinter.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        ipRow.addView(etIp);
        ipRow.addView(btnSearchPrinter);

        LinearLayout topButtons = new LinearLayout(this);
        topButtons.setOrientation(LinearLayout.HORIZONTAL);
        topButtons.setPadding(0, 10, 0, 4);
        Button btnSelectFile = makeButton("Выбрать файл", accentBlue, Color.WHITE);
        LinearLayout.LayoutParams lpSelect = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        btnSelectFile.setLayoutParams(lpSelect);

        btnAddFile = makeButton("+ файл", cardDark, textLight);
        btnAddFile.setBackground(makeBox(cardDark, borderGray, 8));
        LinearLayout.LayoutParams lpAdd = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lpAdd.setMargins(14, 0, 0, 0);
        btnAddFile.setLayoutParams(lpAdd);
        btnAddFile.setVisibility(View.GONE);
        topButtons.addView(btnSelectFile);
        topButtons.addView(btnAddFile);

        tvFileStatus = new TextView(this);
        tvFileStatus.setText("Файл не выбран");
        tvFileStatus.setTextColor(textMuted);
        tvFileStatus.setTextSize(13f);
        tvFileStatus.setPadding(4, 2, 4, 8);

        FrameLayout previewBox = new FrameLayout(this);
        previewBox.setBackgroundColor(Color.parseColor("#101010"));
        previewBox.setPadding(24, 24, 24, 24);
        LinearLayout.LayoutParams lpPreview = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (getResources().getDisplayMetrics().heightPixels * 0.40f)
        );
        lpPreview.setMargins(0, 0, 0, 10);
        previewBox.setLayoutParams(lpPreview);

        ivPreview = new ImageView(this);
        ivPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ivPreview.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER
        ));
        previewBox.addView(ivPreview);

        root.addView(ipRow);
        root.addView(topButtons);
        root.addView(tvFileStatus);
        root.addView(previewBox);
        btnRemoveSecond = makeButton("Отменить", cardDark, Color.parseColor("#FF4B4B"));
        btnRemoveSecond.setBackground(makeBox(cardDark, borderGray, 8));
        LinearLayout.LayoutParams lpRem = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lpRem.setMargins(0, 0, 0, 8);
        btnRemoveSecond.setLayoutParams(lpRem);
        btnRemoveSecond.setVisibility(View.GONE);
        root.addView(btnRemoveSecond);

        spColorMode = addDropdown(layout, "Цветной режим:", new String[]{
                "Монохромная",
                "Цветная печать"
        }, cardDark, borderGray, textLight);

        spOrientation = addDropdown(layout, "Ориентация:", new String[]{
                "Авто",
                "Книжная",
                "Альбомная"
        }, cardDark, borderGray, textLight);

        TextView lblCopies = new TextView(this);
        lblCopies.setText("Копии:");
        lblCopies.setTextColor(textLight);
        lblCopies.setTextSize(14f);
        lblCopies.setPadding(0, 12, 0, 10);
        layout.addView(lblCopies);

        LinearLayout copiesRow = new LinearLayout(this);
        copiesRow.setOrientation(LinearLayout.HORIZONTAL);
        copiesRow.setGravity(Gravity.CENTER_VERTICAL);
        copiesRow.setPadding(0, 0, 0, 16);

        tvCopiesValue = new TextView(this);
        tvCopiesValue.setText("1");
        tvCopiesValue.setTextColor(textLight);
        tvCopiesValue.setTextSize(16f);
        tvCopiesValue.setBackground(makeBox(cardDark, borderGray, 6));
        tvCopiesValue.setPadding(36, 18, 36, 18);
        tvCopiesValue.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnMinus = makeButton("−", cardDark, textLight);
        btnMinus.setBackground(makeBox(cardDark, borderGray, 6));
        LinearLayout.LayoutParams lpPm = new LinearLayout.LayoutParams(120, LinearLayout.LayoutParams.WRAP_CONTENT);
        lpPm.setMargins(16, 0, 0, 0);
        btnMinus.setLayoutParams(lpPm);

        Button btnPlus = makeButton("+", cardDark, textLight);
        btnPlus.setBackground(makeBox(cardDark, borderGray, 6));
        btnPlus.setLayoutParams(lpPm);

        copiesRow.addView(tvCopiesValue);
        copiesRow.addView(btnMinus);
        copiesRow.addView(btnPlus);
        layout.addView(copiesRow);

        spPaperSize = addDropdown(layout, "Размер бумаги:", new String[]{
                "A4 (21.00 см × 29.70 см)",
                "A5 (14.80 см × 21.00 см)",
                "10×15 см (Фото 4×6\")"
        }, cardDark, borderGray, textLight);

        spMediaType = addDropdown(layout, "Бумага:", new String[]{
                "Обычная",
                "Фотобумага"
        }, cardDark, borderGray, textLight);

        spQuality = addDropdown(layout, "Качество печати:", new String[]{
                "Стандарт",
                "Черновик",
                "Высокое"
        }, cardDark, borderGray, textLight);

        spPhotoFit = addDropdown(layout, "Подбор размера:", new String[]{
                "Вписать целиком (без обрезки)",
                "Заполнить (обрезать края)",
                "Реальный размер (по DPI файла)"
}, cardDark, borderGray, textLight);
spMargins = addDropdown(layout, "Поля страниц:", new String[]{
"Обычные (6 мм)",
"Узкие (3 мм)",
"Без полей (0 мм)"
}, cardDark, borderGray, textLight);
spBorderlessInk = addDropdown(layout, "Краска без полей:", new String[]{
"Как Canon (экономно)",
"Ярче (как с полями)"
}, cardDark, borderGray, textLight);
tvBorderlessInkLabel = (TextView) layout.getChildAt(layout.indexOfChild(spBorderlessInk) - 1);
spBorderlessInk.setVisibility(View.GONE);
tvBorderlessInkLabel.setVisibility(View.GONE);
Button btnPrint = makeButton("ПЕЧАТАТЬ", accentBlue, Color.WHITE);
btnPrint.setTextSize(16f);
btnPrint.setTypeface(null, Typeface.BOLD);
LinearLayout.LayoutParams lpPrint = new LinearLayout.LayoutParams(
LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
);
lpPrint.setMargins(0, 28, 0, 20);
btnPrint.setLayoutParams(lpPrint);
layout.addView(btnPrint);
btnCancel = makeButton("ПРЕРВАТЬ ПЕЧАТЬ", cardDark, textLight);
btnCancel.setBackground(makeBox(cardDark, borderGray, 8));
setCancelActive(false);
LinearLayout.LayoutParams lpCancel = new LinearLayout.LayoutParams(
LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
);
lpCancel.setMargins(0, 0, 0, 20);
btnCancel.setLayoutParams(lpCancel);
layout.addView(btnCancel);
btnCancel.setOnClickListener(v -> {
CanonIvec.requestCancel();
setCancelActive(false);
tvLog.setVisibility(View.VISIBLE);
tvLog.setText("Прерываю печать...");
});
// ОТЛАДКА: полный отчёт последней печати + кнопка копирования (потом убрать)
btnCopyReport = makeButton("Скопировать отчёт", cardDark, textLight);
btnCopyReport.setBackground(makeBox(cardDark, borderGray, 8));
LinearLayout.LayoutParams lpCopy = new LinearLayout.LayoutParams(
LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
);
lpCopy.setMargins(0, 0, 0, 12);
btnCopyReport.setLayoutParams(lpCopy);
btnCopyReport.setVisibility(View.GONE);
btnCopyReport.setOnClickListener(v -> {
try {
android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
cm.setPrimaryClip(android.content.ClipData.newPlainText("MP495 отчёт", lastReport));
toast("Отчёт скопирован");
} catch (Throwable t) {
toast("Не удалось скопировать: " + t.getMessage());
}
});
layout.addView(btnCopyReport);
tvReport = new TextView(this);
tvReport.setTextIsSelectable(true);
tvReport.setTextColor(textLight);
tvReport.setTextSize(11f);
tvReport.setTypeface(android.graphics.Typeface.MONOSPACE);
tvReport.setBackground(makeBox(cardDark, borderGray, 8));
tvReport.setPadding(20, 16, 20, 16);
tvReport.setVisibility(View.GONE);
LinearLayout.LayoutParams lpRep = new LinearLayout.LayoutParams(
LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
);
lpRep.setMargins(0, 0, 0, 20);
tvReport.setLayoutParams(lpRep);
layout.addView(tvReport);
tvLog = new TextView(this);
tvLog.setTextIsSelectable(true);
tvLog.setTextColor(textLight);
tvLog.setTextSize(13f);
tvLog.setBackground(makeBox(cardDark, borderGray, 8));
tvLog.setPadding(24, 20, 24, 20);
tvLog.setVisibility(View.GONE);
tvLog.setTextIsSelectable(false);
tvLog.setPadding(24, 12, 24, 12);
tvLog.setMaxLines(4);
tvLog.setOnLongClickListener(v -> {
if (lastReport != null && !lastReport.isEmpty()) {
showingFull = !showingFull;
tvLog.setMaxLines(showingFull ? 12 : 4);
tvLog.setText(showingFull ? lastReport : lastShort);
}
return true;
});
LinearLayout.LayoutParams lpLog = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
lpLog.setMargins(0, 0, 0, 8);
tvLog.setLayoutParams(lpLog);
root.addView(tvLog);
ScrollView scroll = new ScrollView(this);
scroll.setBackgroundColor(bgDark);
scroll.addView(layout);
root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
setContentView(root);
AdapterView.OnItemSelectedListener previewListener = new AdapterView.OnItemSelectedListener() {
@Override
public void onItemSelected(AdapterView parent, View view, int position, long id) {
if (view instanceof TextView) ((TextView) view).setTextColor(textLight);
updatePreview();
}
@Override
public void onNothingSelected(AdapterView parent) {}
};
spColorMode.setOnItemSelectedListener(previewListener);
spOrientation.setOnItemSelectedListener(previewListener);
spPaperSize.setOnItemSelectedListener(previewListener);
spPhotoFit.setOnItemSelectedListener(previewListener);
spMargins.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
@Override
public void onItemSelected(AdapterView parent, View view, int position, long id) {
if (view instanceof TextView) ((TextView) view).setTextColor(textLight);
// Без полей принтер печатает только в "Стандарте" цветными чернилами (как драйвер Canon)
boolean bl = (position == 2);
if (bl) spQuality.setSelection(0);
spQuality.setEnabled(!bl);
spQuality.setAlpha(bl ? 0.5f : 1f);
spBorderlessInk.setVisibility(bl ? View.VISIBLE : View.GONE);
tvBorderlessInkLabel.setVisibility(bl ? View.VISIBLE : View.GONE);
updatePreview();
}
@Override
public void onNothingSelected(AdapterView parent) {}
});
btnMinus.setOnClickListener(v -> {
if (copiesCount > 1) {
copiesCount--;
tvCopiesValue.setText(String.valueOf(copiesCount));
}
});
btnPlus.setOnClickListener(v -> {
if (copiesCount < 99) {
copiesCount++;
tvCopiesValue.setText(String.valueOf(copiesCount));
}
});
btnSearchPrinter.setOnClickListener(v -> discoverPrinters(true));
Intent intent = getIntent();
if (intent != null && Intent.ACTION_SEND.equals(intent.getAction())) {
Uri sharedUri = (Uri) intent.getParcelableExtra(Intent.EXTRA_STREAM);
if (sharedUri != null) {
selectAndPreviewUri(sharedUri, "Получен файл: ");
}
} else {
updatePreview();
}
btnSelectFile.setOnClickListener(v -> {
            try {
                Intent pickIntent = new Intent(Intent.ACTION_GET_CONTENT);
                pickIntent.addCategory(Intent.CATEGORY_OPENABLE);
                pickIntent.setType("*/*");
                pickIntent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/pdf"});
                pickIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(Intent.createChooser(pickIntent, "Выберите файл"), REQ_PICK_FILE);
            } catch (Exception e) {
                toast("Ошибка открытия выбора файлов: " + e.getMessage());
            }
        });
btnAddFile.setOnClickListener(v -> {
try {
Intent pick2 = new Intent(Intent.ACTION_GET_CONTENT);
pick2.addCategory(Intent.CATEGORY_OPENABLE);
pick2.setType("*/*");
pick2.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/pdf"});
pick2.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
startActivityForResult(Intent.createChooser(pick2, "Выберите второй файл"), REQ_PICK_FILE2);
} catch (Exception e) {
toast("Ошибка открытия выбора файлов: " + e.getMessage());
}
});
btnRemoveSecond.setOnClickListener(v -> clearSecond());
btnPrint.setOnClickListener(v -> {
if (selectedUri == null) {
Toast.makeText(this, "Сначала выберите файл!", Toast.LENGTH_SHORT).show();
return;
}
final Uri uri = selectedUri;
final Uri uri2 = selectedUri2;
btnRemoveSecond.setEnabled(false);
btnAddFile.setEnabled(false);
final String ip = etIp.getText().toString().trim();
prefs.edit().putString("printer_ip", ip).apply();
final boolean blackOnly = (spColorMode.getSelectedItemPosition() == 0);
final int orientMode = spOrientation.getSelectedItemPosition();
final int paperIdx = spPaperSize.getSelectedItemPosition();
final String m = (spMediaType.getSelectedItemPosition() == 0) ? "plain" : "glossy";
int qPos = spQuality.getSelectedItemPosition();
final String q = ((qPos == 1) ? "draft" : (qPos == 2 ? "high" : "standard")) + "|w";
final int fitMode = spPhotoFit.getSelectedItemPosition();
final int marginIdx = spMargins.getSelectedItemPosition();
borderlessBoost = spBorderlessInk.getSelectedItemPosition() == 1;
final int copies = copiesCount;
btnPrint.setEnabled(false);
setCancelActive(true);
getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
tvLog.removeCallbacks(hideStatus);
showingFull = false;
tvLog.setMaxLines(4);
tvLog.setVisibility(View.VISIBLE);
tvLog.setText("Подготовка печати...");
new Thread(() -> {
bindToWifiNetwork();
android.net.wifi.WifiManager.WifiLock wl = null;
android.os.PowerManager.WakeLock pw = null;
try {
android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
wl = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mp495:wifi");
wl.setReferenceCounted(false);
wl.acquire();
android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
pw = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "mp495:print");
pw.setReferenceCounted(false);
pw.acquire(30 * 60 * 1000L);
} catch (Throwable ignored) { }
String res;
try {
String xmlDir = nativeError == null ? extractAssetsIfNeeded() : "";
res = processAndPrint(uri, uri2, ip, blackOnly, orientMode, paperIdx, q, m, fitMode, marginIdx, copies, xmlDir);
} catch (Throwable t) {
res = "Ошибка: " + t;
}
try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable ignored) { }
try { if (pw != null && pw.isHeld()) pw.release(); } catch (Throwable ignored) { }
final String out = res;
final String shortOut = shortResult(res);
runOnUiThread(() -> {
getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
lastReport = out;
lastShort = shortOut;
tvReport.setText(out);
tvReport.setVisibility(View.VISIBLE);
btnCopyReport.setVisibility(View.VISIBLE);
tvLog.setVisibility(View.VISIBLE);
tvLog.setText(shortOut);
tvLog.removeCallbacks(hideStatus);
tvLog.postDelayed(hideStatus, 5000);
btnPrint.setEnabled(true);
setCancelActive(false);
btnRemoveSecond.setEnabled(true);
btnAddFile.setEnabled(true);
});
}).start();
});
new Thread(() -> {
bindToWifiNetwork();
if (nativeError == null) {
synchronized (NATIVE_LOCK) {
try { nativeInfo(extractAssetsIfNeeded()); } catch (Throwable ignored) { }
}
}
}).start();
discoverPrinters(false);
}
private Network bindToWifiNetwork() {
try {
ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
if (cm == null) return null;
for (Network net : cm.getAllNetworks()) {
NetworkCapabilities caps = cm.getNetworkCapabilities(net);
if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
cm.bindProcessToNetwork(net);
return net;
}
}
} catch (Exception ignored) {}
return null;
}
private void discoverPrinters(boolean manualClick) {
if (manualClick) toast("Поиск принтеров...");
new Thread(() -> {
Network wifiNet = bindToWifiNetwork();
LinkedHashMap found = new LinkedHashMap();
try (DatagramSocket sock = new DatagramSocket(null)) {
sock.setReuseAddress(true);
sock.setBroadcast(true);
sock.setSoTimeout(1500);
sock.bind(new InetSocketAddress(0));
if (wifiNet != null) {
wifiNet.bindSocket(sock);
}
byte[] discover = new byte[] {
0x42, 0x4A, 0x4E, 0x50,
0x01, 0x01, 0x00, 0x00,
0x00, 0x01, 0x00, 0x00,
0x00, 0x00, 0x00, 0x00
};
ArrayList targets = new ArrayList();
targets.add(InetAddress.getByName("255.255.255.255"));
try {
WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
if (wm != null) {
DhcpInfo dhcp = wm.getDhcpInfo();
if (dhcp != null && dhcp.ipAddress != 0 && dhcp.netmask != 0) {
int broadcast = (dhcp.ipAddress & dhcp.netmask) | ~dhcp.netmask;
byte[] quads = ByteBuffer.allocate(4).putInt(Integer.reverseBytes(broadcast)).array();
targets.add(InetAddress.getByAddress(quads));
}
}
} catch (Exception ignored) {}
for (int attempt = 0; attempt < 2; attempt++) {
for (int t = 0; t < targets.size(); t++) {
try {
InetAddress target = (InetAddress) targets.get(t);
sock.send(new DatagramPacket(discover, discover.length, target, 8611));
} catch (Exception ignored) {}
}
                    long end = System.currentTimeMillis() + 1400;
                    ByteBuffer bb = ByteBuffer.allocate(512);
                    byte[] buf = bb.array();
                    while (System.currentTimeMillis() < end) {
                        try {
                            DatagramPacket resp = new DatagramPacket(buf, buf.length);
                            sock.receive(resp);
                            if (resp.getLength() >= 16 &&
                                    bb.get(0) == 'B' && bb.get(1) == 'J' && bb.get(2) == 'N' && bb.get(3) == 'P') {

String ip = resp.getAddress().getHostAddress();
String rawText = new String(buf, 16, resp.getLength() - 16, StandardCharsets.US_ASCII)
.replaceAll("[^ -~]", " ").trim();
String model = "Canon BJNP Printer";
int mdlIdx = rawText.indexOf("MDL:");
if (mdlIdx >= 0) {
int semi = rawText.indexOf(';', mdlIdx);
model = (semi > mdlIdx) ? rawText.substring(mdlIdx + 4, semi) : rawText.substring(mdlIdx + 4);
}
if (ip != null) {
found.put(ip, model.trim());
}
}
} catch (Exception timeout) {
break;
}
}
if (!found.isEmpty()) break;
}
} catch (Exception ignored) {}
runOnUiThread(() -> {
if (found.isEmpty()) {
toast("Принтеры не найдены. Проверьте Wi-Fi или введите IP вручную.");
if (manualClick) {
Toast.makeText(this, "Wi-Fi принтеры не найдены", Toast.LENGTH_SHORT).show();
}
return;
}
final ArrayList ips = new ArrayList(found.keySet());
final String[] labels = new String[ips.size()];
for (int i = 0; i < ips.size(); i++) {
String ip = (String) ips.get(i);
labels[i] = found.get(ip) + " (" + ip + ")";
}
toast("Найдено принтеров: " + ips.size());
new AlertDialog.Builder(this)
.setTitle("Выберите Wi-Fi принтер")
.setItems(labels, (dialog, which) -> {
String chosenIp = (String) ips.get(which);
etIp.setText(chosenIp);
getSharedPreferences("mp495_prefs", Context.MODE_PRIVATE)
.edit().putString("printer_ip", chosenIp).apply();
toast("Выбран принтер: " + labels[which]);
})
.setNegativeButton("Отмена", null)
.show();
});
}).start();
}
@Override
protected void onActivityResult(int requestCode, int resultCode, Intent data) {
super.onActivityResult(requestCode, resultCode, data);
if (requestCode == REQ_PICK_FILE && resultCode == Activity.RESULT_OK && data != null) {
Uri uri = data.getData();
if (uri != null) {
selectAndPreviewUri(uri, "Файл: ");
}
} else if (requestCode == REQ_PICK_FILE2 && resultCode == Activity.RESULT_OK && data != null) {
Uri uri2 = data.getData();
if (uri2 != null) {
selectSecondUri(uri2);
}
}
}
private void selectAndPreviewUri(Uri uri, String prefix) {
selectedUri = uri;
name1 = String.valueOf(uri.getLastPathSegment());
tvFileStatus.setText(prefix + name1 + (name2.isEmpty() ? "" : " + " + name2));
new Thread(() -> {
Bitmap bmp = null;
try {
String mime = getContentResolver().getType(uri);
if (mime == null) mime = "";
if (mime.contains("pdf") || uri.toString().toLowerCase().endsWith(".pdf")) {
ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
if (pfd != null) {
try (PdfRenderer renderer = new PdfRenderer(pfd)) {
bmp = renderPdfPage(renderer, 0, 840, 1188);
} finally {
pfd.close();
}
}
} else {
bmp = loadImage(uri, 1200);
}
} catch (Exception ignored) {}
final Bitmap loaded = bmp;
final Float mmLoaded = LAST_MM.get();
runOnUiThread(() -> {
if (previewSourceBitmap != null && !previewSourceBitmap.isRecycled()) {
previewSourceBitmap.recycle();
}
previewSourceBitmap = loaded;
previewSourceMm = mmLoaded != null ? mmLoaded : -1f;
updateSecondUi();
updatePreview();
});
}).start();
}
private void updateSecondUi() {
btnAddFile.setVisibility(previewSourceBitmap != null ? View.VISIBLE : View.GONE);
btnRemoveSecond.setVisibility(selectedUri2 != null ? View.VISIBLE : View.GONE);
}

private void clearSecond() {
selectedUri2 = null;
name2 = "";
if (previewSourceBitmap2 != null && !previewSourceBitmap2.isRecycled()) previewSourceBitmap2.recycle();
previewSourceBitmap2 = null;
tvFileStatus.setText("Файл: " + name1);
updateSecondUi();
updatePreview();
}

private void selectSecondUri(Uri uri) {
selectedUri2 = uri;
name2 = String.valueOf(uri.getLastPathSegment());
tvFileStatus.setText("Файл: " + name1 + " + " + name2);
new Thread(() -> {
Bitmap bmp = null;
try {
bmp = loadFirstPage(uri, 840, 1200);
} catch (Exception ignored) { }
final Bitmap loaded = bmp;
runOnUiThread(() -> {
if (loaded == null) {
toast("Не удалось открыть второй файл");
clearSecond();
return;
}
if (previewSourceBitmap2 != null && !previewSourceBitmap2.isRecycled()) previewSourceBitmap2.recycle();
previewSourceBitmap2 = loaded;
updateSecondUi();
updatePreview();
});
}).start();
}

/** Первая страница PDF или картинка целиком (для объединения двух файлов на листе). */
private Bitmap loadFirstPage(Uri uri, int maxW, int maxH) throws IOException {
String mime = getContentResolver().getType(uri);
if (mime == null) mime = "";
if (mime.contains("pdf") || uri.toString().toLowerCase().endsWith(".pdf")) {
ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
if (pfd == null) return null;
try (PdfRenderer renderer = new PdfRenderer(pfd)) {
return renderPdfPage(renderer, 0, maxW, maxH);
} finally {
pfd.close();
}
}
return loadImage(uri, maxH);
}

private static double fitArea(Bitmap b, float w, float h) {
float s = Math.min(w / b.getWidth(), h / b.getHeight());
return (double) s * s * b.getWidth() * b.getHeight();
}

private void drawFitted(Canvas canvas, Bitmap src, RectF slot, int fitMode) {
float sw = src.getWidth(), sh = src.getHeight();
float scale;
if (fitMode == 1) scale = Math.max(slot.width() / sw, slot.height() / sh);
else scale = Math.min(slot.width() / sw, slot.height() / sh);   // "вписать"; реальный размер для двух картинок = вписать
float dw = sw * scale, dh = sh * scale;
float l = slot.left + (slot.width() - dw) / 2f;
float t = slot.top + (slot.height() - dh) / 2f;
Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
canvas.save();
canvas.clipRect(slot);
canvas.drawBitmap(src, null, new RectF(l, t, l + dw, t + dh), paint);
canvas.restore();
}

/**
 * Две картинки на одном листе: одна над другой (лист книжный) или рядом (лист альбомный).
 * При ориентации "Авто" расположение выбирается по размеру результата.
 */
/** Поле в пикселях листа (300 dpi = 11,81 пикс/мм): 6 мм, 3 мм или 0. */
private boolean printBorderless = false;
private static float marginPx(int idx, float pxPerMm) {
return (idx == 0 ? 6f : (idx == 1 ? 3f : 0f)) * pxPerMm;
}
private static float paperWidthMm(int paperIdx) {
return paperIdx == 2 ? 101.6f : (paperIdx == 1 ? 148f : 210f);
}
private Bitmap buildComposite(Bitmap a, Bitmap b, int pw, int ph, int orientMode, int fitMode, int marginIdx, float pxPerMm) {
boolean stack;
if (orientMode == 1) stack = true;
else if (orientMode == 2) stack = false;
else {
double sStack = fitArea(a, pw, ph / 2f) + fitArea(b, pw, ph / 2f);
double sSide = fitArea(a, ph / 2f, pw) + fitArea(b, ph / 2f, pw);
stack = sStack >= sSide;
}
int cw = stack ? pw : ph;
int ch = stack ? ph : pw;
Bitmap out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
Canvas canvas = new Canvas(out);
canvas.drawColor(Color.WHITE);
float padX = marginPx(marginIdx, pxPerMm), padY = padX;
RectF content = new RectF(padX, padY, cw - padX, ch - padY);
RectF r1, r2;
if (stack) {
float gap = Math.max(padY, ch * 0.01f);
float mid = (content.top + content.bottom) / 2f;
r1 = new RectF(content.left, content.top, content.right, mid - gap / 2f);
r2 = new RectF(content.left, mid + gap / 2f, content.right, content.bottom);
} else {
float gap = Math.max(padX, cw * 0.01f);
float mid = (content.left + content.right) / 2f;
r1 = new RectF(content.left, content.top, mid - gap / 2f, content.bottom);
r2 = new RectF(mid + gap / 2f, content.top, content.right, content.bottom);
}
drawFitted(canvas, a, r1, fitMode);
drawFitted(canvas, b, r2, fitMode);
return out;
}

private void updatePreview() {
int paperIdx = spPaperSize.getSelectedItemPosition();
int orientMode = spOrientation.getSelectedItemPosition();
boolean blackOnly = (spColorMode.getSelectedItemPosition() == 0);
int fitMode = spPhotoFit.getSelectedItemPosition();
int marginIdx = spMargins.getSelectedItemPosition();
int sheetW = (paperIdx == 2) ? 400 : 420;
int sheetH = (paperIdx == 2) ? 600 : 594;
Bitmap srcForPreview = previewSourceBitmap;
Bitmap composite = null;
if (previewSourceBitmap != null && previewSourceBitmap2 != null
&& !previewSourceBitmap.isRecycled() && !previewSourceBitmap2.isRecycled()) {
float ppm = sheetW / paperWidthMm(paperIdx);
composite = buildComposite(previewSourceBitmap, previewSourceBitmap2, sheetW, sheetH, orientMode, fitMode, marginIdx, ppm);
srcForPreview = composite;
fitMode = 0;
marginIdx = 2;
}
boolean landscape = (orientMode == 2) ||
(orientMode == 0 && srcForPreview != null && srcForPreview.getWidth() > srcForPreview.getHeight());
if (composite != null) landscape = composite.getWidth() > composite.getHeight();
if (landscape) {
int tmp = sheetW;
sheetW = sheetH;
sheetH = tmp;
}
float ppm2 = Math.min(sheetW, sheetH) / paperWidthMm(paperIdx);
Bitmap previewSheet = composeSheet(srcForPreview, sheetW, sheetH, false, blackOnly, fitMode, marginIdx, ppm2,
composite != null ? -1f : previewSourceMm);
if (composite != null) composite.recycle();
ivPreview.setImageBitmap(previewSheet);
}
private Bitmap composeSheet(Bitmap src, int targetW, int targetH, boolean rotateToPortrait,
boolean blackOnly, int fitMode, int marginIdx, float pxPerMm, float srcWidthMm) {
Bitmap sheet = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
Canvas canvas = new Canvas(sheet);
canvas.drawColor(Color.WHITE);
if (src != null && !src.isRecycled()) {
int padX = Math.round(marginPx(marginIdx, pxPerMm));
int padY = padX;
RectF content = new RectF(padX, padY, targetW - padX, targetH - padY);
float availW = content.width();
float availH = content.height();
float srcW = src.getWidth();
float srcH = src.getHeight();
float scale;
if (fitMode == 1) {
scale = Math.max(availW / srcW, availH / srcH);
} else if (fitMode == 2) {
// реальный размер: ширина картинки в мм из файла (DPI, для PDF - размер страницы);
// если не помещается в лист с полями - уменьшается до вписанного размера
float fit = Math.min(availW / srcW, availH / srcH);
scale = srcWidthMm > 0 ? Math.min(fit, srcWidthMm * pxPerMm / srcW) : fit;
} else {
scale = Math.min(availW / srcW, availH / srcH);
}
float drawW = srcW * scale;
float drawH = srcH * scale;
float left = content.left + (availW - drawW) / 2f;
float top = content.top + (availH - drawH) / 2f;
Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
if (blackOnly) {
ColorMatrix cm = new ColorMatrix();
cm.setSaturation(0f);
paint.setColorFilter(new ColorMatrixColorFilter(cm));
}
canvas.save();
canvas.clipRect(content);
canvas.drawBitmap(src, null, new RectF(left, top, left + drawW, top + drawH), paint);
canvas.restore();
}
if (rotateToPortrait) {
Matrix m = new Matrix();
m.postRotate(90);
Bitmap rotated = Bitmap.createBitmap(sheet, 0, 0, sheet.getWidth(), sheet.getHeight(), m, true);
sheet.recycle();
return rotated;
}
return sheet;
}
private String extractAssetsIfNeeded() throws IOException {
// Распаковка данных Gutenprint. Один поток за раз (раньше прогрев при запуске и нажатие "Печатать"
// распаковывали одновременно: один удалял папку, пока другой в неё писал - драйвер "не находился").
synchronized (ASSET_LOCK) {
File root = new File(getFilesDir(), "gutenprint");
File dir = new File(root, "xml");
File marker = new File(root, ".extracted_v" + ASSETS_VERSION);
File[] probe = dir.listFiles();
boolean ok = marker.exists() && probe != null && probe.length > 0;
if (!ok) {
root.mkdirs();
File tmp = new File(root, "xml.tmp");
deleteRecursive(tmp);
copyAssetFolder("gutenprint/xml", tmp);
deleteRecursive(dir);
if (!tmp.renameTo(dir)) {
deleteRecursive(dir);
copyAssetFolder("gutenprint/xml", dir);
deleteRecursive(tmp);
}
File[] old = root.listFiles();
if (old != null) for (File f : old) if (f.getName().startsWith(".extracted_v")) f.delete();
if (!marker.createNewFile() && !marker.exists()) {
throw new IOException("Не удалось создать маркер " + marker);
}
}
return dir.getAbsolutePath();
}
}
private void deleteRecursive(File f) {
if (!f.exists()) return;
File[] kids = f.listFiles();
if (kids != null) for (File k : kids) deleteRecursive(k);
//noinspection ResultOfMethodCallIgnored
f.delete();
}
private void copyAssetFolder(String path, File dest) throws IOException {
String[] list = getAssets().list(path);
if (list == null || list.length == 0) {
File parent = dest.getParentFile();
if (parent != null) parent.mkdirs();
try (InputStream in = getAssets().open(path);
OutputStream out = new FileOutputStream(dest)) {
byte[] buf = new byte[65536];
int n;
while ((n = in.read(buf)) > 0) {
out.write(buf, 0, n);
}
}
} else {
dest.mkdirs();
for (String file : list) {
copyAssetFolder(path + "/" + file, new File(dest, file));
}
}
}
private String processAndPrint(Uri uri, Uri uri2, String ip, boolean blackOnly, int orientMode, int paperIdx,
String quality, String media, int fitMode, int marginIdx,
int copies, String xmlDir) throws IOException {
int baseW = (paperIdx == 1) ? 1748 : (paperIdx == 2 ? 1181 : PAGE_W);
int baseH = (paperIdx == 1) ? 2480 : (paperIdx == 2 ? 1772 : PAGE_H);
String mime = getContentResolver().getType(uri);
if (mime == null) mime = "";
printBorderless = (marginIdx == 2);
boolean isPdf = mime.contains("pdf") || uri.toString().toLowerCase().endsWith(".pdf");
String last = "OK";
if (uri2 != null) {
for (int copy = 1; copy <= copies; copy++) {
showLog("Подготовка печати" + (copies > 1 ? ": копия " + copy + " из " + copies : "") + "...");
Bitmap a = loadFirstPage(uri, baseW, baseH);
Bitmap b = loadFirstPage(uri2, baseW, baseH);
if (a == null || b == null) return "Не удалось декодировать изображение";
Bitmap comp = buildComposite(a, b, baseW, baseH, orientMode, fitMode, marginIdx, baseW / paperWidthMm(paperIdx));
a.recycle();
b.recycle();
last = layoutAndPrintBitmap(comp, ip, blackOnly, orientMode, baseW, baseH, quality, media, 0, 2, xmlDir, -1f);
if (!last.startsWith("OK")) return last;
if (copy < copies) { showLog("Пауза перед следующей копией..."); pauseBetweenJobs(); }
}
return last;
}
for (int copy = 1; copy <= copies; copy++) {
if (isPdf) {
ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
if (pfd == null) return "Ошибка открытия PDF";
try (PdfRenderer renderer = new PdfRenderer(pfd)) {
int total = renderer.getPageCount();
for (int i = 0; i < total; i++) {
showLog("Подготовка печати: копия " + copy + " из " + copies + ", страница " + (i + 1) + " из " + total + "...");
Bitmap rawPage = renderPdfPage(renderer, i, baseW, baseH);
Float pageMm = LAST_MM.get();
last = layoutAndPrintBitmap(rawPage, ip, blackOnly, orientMode, baseW, baseH, quality, media, fitMode, marginIdx, xmlDir, pageMm != null ? pageMm : -1f);
if (!last.startsWith("OK")) return last;
if (i + 1 < total || copy < copies) { showLog("Пауза перед следующей страницей..."); pauseBetweenJobs(); }
}
} finally {
pfd.close();
}
} else {
showLog("Подготовка печати" + (copies > 1 ? ": копия " + copy + " из " + copies : "") + "...");
Bitmap bmp = loadImage(uri, baseH);
if (bmp == null) return "Не удалось декодировать изображение";
Float imgMm = LAST_MM.get();
last = layoutAndPrintBitmap(bmp, ip, blackOnly, orientMode, baseW, baseH, quality, media, fitMode, marginIdx, xmlDir, imgMm != null ? imgMm : -1f);
if (!last.startsWith("OK")) return last;
if (copy < copies) { showLog("Пауза перед следующей копией..."); pauseBetweenJobs(); }
}
}
return last;
}
private void pauseBetweenJobs() {
try { Thread.sleep(4000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
}
private String layoutAndPrintBitmap(Bitmap src, String ip, boolean blackOnly, int orientMode,
int baseW, int baseH, String quality, String media,
int fitMode, int marginIdx, String xmlDir, float srcWidthMm) {
Bitmap sheet = null;
try {
boolean landscape = (orientMode == 2) ||
(orientMode == 0 && src.getWidth() > src.getHeight());
int targetW = landscape ? baseH : baseW;
int targetH = landscape ? baseW : baseH;
CanonIvec.borderless = printBorderless;
sheet = composeSheet(src, targetW, targetH, landscape, blackOnly, fitMode, marginIdx, Math.min(baseW, baseH) / (baseW == 1181 ? 101.6f : (baseW == 1748 ? 148f : 210f)), srcWidthMm);
src.recycle();
// Цвет, качество "стандарт": как Canon PRINT - отправляем JPEG, цвет и растр делает сам принтер
// Без полей - растр, как драйвер Canon: цветные чернила CMY, стандартное качество
// (JPEG с borderlessprint=ON принтер на обычной бумаге печатает с полями)
boolean jpegStd = !printBorderless && !blackOnly && quality.replaceAll("\\|.$", "").equals("standard");
if (nativeError == null && !jpegStd) {
int w2 = sheet.getWidth(), h2 = sheet.getHeight();
ByteBuffer buf = ByteBuffer.allocate(sheet.getByteCount());
sheet.copyPixelsToBuffer(buf);
boolean pageWhite = sampleMeanLuma(sheet) > 0.80;
String qBase = printBorderless ? "standard" : quality.replaceAll("\\|.$", "");
boolean nativeBlack = blackOnly && !printBorderless;
boolean ws = quality.endsWith("|w");
boolean photo = "glossy".equals(media);
String gr = "";
byte[] raster = null;
synchronized (NATIVE_LOCK) {
gr = nativePrintPage("", buf.array(), w2, h2, nativeBlack, qBase + (ws ? "|w" : "|g") + (printBorderless ? "b" : ""), media, xmlDir);
raster = nativeTakeStream();
}
CanonIvec.rasterReady = false;
if (raster != null && printBorderless && gr.startsWith("OK")) {
// без полей: свой растр по образцу драйвера Canon вместо растра Gutenprint
showLog("Готовлю растр без полей...");
final Bitmap shb = sheet;
final int sbw = shb.getWidth(), sbh = shb.getHeight();
byte[] body = BorderlessRaster.build(new BorderlessRaster.Rows() {
public int width() { return sbw; }
public int height() { return sbh; }
public void row(int y, int[] out) { shb.getPixels(out, 0, sbw, 0, y, sbw, 1); }
}, photo, borderlessBoost);
byte[] spliced = CanonIvec.spliceRaster(raster, body);
if (spliced != null) {
raster = spliced;
CanonIvec.rasterReady = true;
}
}
if (raster != null && gr.startsWith("OK")) {
String rr = CanonIvec.printRaster(ip, raster, qBase.equals("draft") ? 1 : (qBase.equals("high") ? 3 : 2), nativeBlack, photo, pageWhite, CanonIvec.nextJobId(), this::showLog);
return rr + "\n" + gr;
}
if (nativeBlack || printBorderless) return "ERR: не удалось сформировать растр\n" + gr;
// для цвета при сбое растра - запасной путь через JPEG
}
java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
sheet.compress(Bitmap.CompressFormat.JPEG, 100, bos);
byte[] jpeg = bos.toByteArray();
String paperSize = (baseW == 1181) ? "na_index-4x6_4x6in" : "iso_a4_210x297mm";
String paperType = "glossy".equals(media) ? "photographic" : "stationery";
return CanonIvec.printJpeg(ip, jpeg, CanonIvec.nextJobId(), paperSize, paperType, this::showLog);
} finally {
if (sheet != null && !sheet.isRecycled()) sheet.recycle();
if (!src.isRecycled()) src.recycle();
}
}
private static double sampleMeanLuma(Bitmap bm) {
long sum = 0; int n = 0;
int w = bm.getWidth(), h = bm.getHeight();
for (int y = 0; y < h; y += 16) {
for (int x = 0; x < w; x += 16) {
int c = bm.getPixel(x, y);
sum += (((c >> 16) & 255) * 3 + ((c >> 8) & 255) * 6 + (c & 255)) / 10;
n++;
}
}
return n == 0 ? 1.0 : sum / (255.0 * n);
}
/** Для почти белой страницы в правильном растре почти нет байтов 0xFF; в негативе белые строки кодируются как 0xFF. */
private static boolean looksNegative(byte[] r) {
int start = 0;
for (int i = 0; i + 2 < Math.min(r.length, 2000); i++) {
if ((r[i] & 255) == 0x1b && r[i + 1] == 0x28 && r[i + 2] == 0x46) { start = i; break; }
}
long ff = 0; long n = Math.max(1, r.length - start);
for (int i = start; i < r.length; i++) if ((r[i] & 255) == 0xff) ff++;
return ff * 100.0 / n > 3.0;
}
private void showLog(String s) {
runOnUiThread(() -> { tvLog.setVisibility(View.VISIBLE); tvLog.setText(s); });
}
private Bitmap renderPdfPage(PdfRenderer renderer, int index, int maxW, int maxH) {
PdfRenderer.Page page = renderer.openPage(index);
try {
float scale = Math.min((float) maxW / page.getWidth(), (float) maxH / page.getHeight());
int w = Math.max(1, Math.round(page.getWidth() * scale));
int h = Math.max(1, Math.round(page.getHeight() * scale));
Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
bmp.eraseColor(Color.WHITE);
LAST_MM.set(page.getWidth() / 72f * 25.4f);   // размер страницы PDF в пунктах (1/72 дюйма)
Matrix m = new Matrix();
m.setScale(scale, scale);
page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
return bmp;
} finally {
page.close();
}
}
private Bitmap loadImage(Uri uri, int maxSide) throws IOException {
BitmapFactory.Options bounds = new BitmapFactory.Options();
bounds.inJustDecodeBounds = true;
try (InputStream in = getContentResolver().openInputStream(uri)) {
if (in == null) return null;
BitmapFactory.decodeStream(in, null, bounds);
}
int sample = 1;
while (Math.max(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2;
BitmapFactory.Options opts = new BitmapFactory.Options();
opts.inSampleSize = sample;
Bitmap raw;
try (InputStream in = getContentResolver().openInputStream(uri)) {
if (in == null) return null;
raw = BitmapFactory.decodeStream(in, null, opts);
}
if (raw == null) return null;
int degrees = 0;
try (InputStream in = getContentResolver().openInputStream(uri)) {
if (in != null) {
int o = new ExifInterface(in).getAttributeInt(
ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
if (o == ExifInterface.ORIENTATION_ROTATE_90) degrees = 90;
else if (o == ExifInterface.ORIENTATION_ROTATE_180) degrees = 180;
else if (o == ExifInterface.ORIENTATION_ROTATE_270) degrees = 270;
}
} catch (Exception ignored) {
}
if (degrees != 0) {
Matrix m = new Matrix();
m.postRotate(degrees);
Bitmap rotated = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
if (rotated != raw) raw.recycle();
raw = rotated;
}
int dispW = (degrees == 90 || degrees == 270) ? bounds.outHeight : bounds.outWidth;
float dpi = readDpi(uri);
LAST_MM.set(dispW / dpi * 25.4f);
return raw;
}

/**
 * DPI картинки из файла: EXIF (XResolution), JFIF (JPEG) или pHYs (PNG).
 * Если в файле не указано - 96 dpi, как принимают Windows и большинство программ печати.
 */
private float readDpi(Uri uri) {
float dpi = -1f;
try (InputStream in = getContentResolver().openInputStream(uri)) {
if (in != null) {
ExifInterface ex = new ExifInterface(in);
double xr = ex.getAttributeDouble(ExifInterface.TAG_X_RESOLUTION, -1);
int unit = ex.getAttributeInt(ExifInterface.TAG_RESOLUTION_UNIT, 2);
if (xr > 0) dpi = (float) (unit == 3 ? xr * 2.54 : xr);
}
} catch (Exception ignored) { }
if (dpi <= 0) {
try (InputStream in = getContentResolver().openInputStream(uri)) {
if (in != null) {
byte[] h = new byte[65536];
int n = 0, r;
while (n < h.length && (r = in.read(h, n, h.length - n)) > 0) n += r;
dpi = headerDpi(h, n);
}
} catch (Exception ignored) { }
}
if (dpi < 30f || dpi > 2400f) dpi = 96f;
return dpi;
}

private static float headerDpi(byte[] h, int n) {
// JPEG JFIF: FF D8 FF E0 len 'J''F''I''F' 0 ver(2) units(1) Xdensity(2) Ydensity(2)
if (n > 18 && (h[0] & 0xff) == 0xFF && (h[1] & 0xff) == 0xD8) {
int i = 2;
while (i + 4 < n && (h[i] & 0xff) == 0xFF) {
int mk = h[i + 1] & 0xff;
int len = ((h[i + 2] & 0xff) << 8) | (h[i + 3] & 0xff);
if (mk == 0xE0 && i + 16 < n && h[i + 4] == 'J' && h[i + 5] == 'F' && h[i + 6] == 'I' && h[i + 7] == 'F') {
int units = h[i + 11] & 0xff;
int xd = ((h[i + 12] & 0xff) << 8) | (h[i + 13] & 0xff);
if (units == 1) return xd;
if (units == 2) return xd * 2.54f;
return -1f;
}
if (mk == 0xDA) break;
i += 2 + len;
}
}
// PNG pHYs: пиксели на метр
if (n > 33 && (h[0] & 0xff) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') {
int i = 8;
while (i + 12 <= n) {
int len = ((h[i] & 0xff) << 24) | ((h[i + 1] & 0xff) << 16) | ((h[i + 2] & 0xff) << 8) | (h[i + 3] & 0xff);
if (h[i + 4] == 'p' && h[i + 5] == 'H' && h[i + 6] == 'Y' && h[i + 7] == 's' && i + 17 <= n) {
long ppm = ((h[i + 8] & 0xffL) << 24) | ((h[i + 9] & 0xffL) << 16) | ((h[i + 10] & 0xffL) << 8) | (h[i + 11] & 0xffL);
int unit = h[i + 16] & 0xff;
if (unit == 1 && ppm > 0) return ppm * 0.0254f;
return -1f;
}
if (h[i + 4] == 'I' && h[i + 5] == 'D' && h[i + 6] == 'A' && h[i + 7] == 'T') break;
if (len < 0 || len > n) break;
i += 12 + len;
}
}
return -1f;
}
private Spinner addDropdown(LinearLayout parent, String label, String[] items, int bg, int border, int textColor) {
TextView tv = new TextView(this);
tv.setText(label);
tv.setTextColor(textColor);
tv.setTextSize(14f);
tv.setPadding(0, 12, 0, 10);
parent.addView(tv);
Spinner sp = new Spinner(this);
sp.setBackground(makeBox(bg, border, 6));
sp.setPadding(20, 16, 20, 16);
ArrayAdapter adapter = new ArrayAdapter(this, android.R.layout.simple_spinner_item, items);
adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
sp.setAdapter(adapter);
LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
);
lp.setMargins(0, 0, 0, 16);
sp.setLayoutParams(lp);
parent.addView(sp);
return sp;
}
private Button makeButton(String text, int bg, int textColor) {
Button b = new Button(this);
b.setText(text);
b.setTextColor(textColor);
b.setAllCaps(false);
b.setBackground(makeBox(bg, bg, 8));
b.setPadding(24, 20, 24, 20);
return b;
}
private GradientDrawable makeBox(int fillColor, int strokeColor, int radiusDp) {
GradientDrawable gd = new GradientDrawable();
gd.setColor(fillColor);
gd.setStroke(2, strokeColor);
gd.setCornerRadius(radiusDp * getResources().getDisplayMetrics().density);
return gd;
}
}
