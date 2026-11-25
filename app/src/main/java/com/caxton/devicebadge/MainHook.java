package com.caxton.devicebadge;

import android.app.Application;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.format.DateFormat;
import android.text.style.ReplacementSpan;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.TextView;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final Pattern TIME_PATTERN =
            Pattern.compile("^\\d{1,2}:\\d{2}(:\\d{2})?(\\s?[APap][Mm])?$");

    private static final ExecutorService DB_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ThreadLocal<Boolean> IN_SPAN_UPDATE = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    // key_id -> deviceIndex (0 = primary phone, 1..4 = linked companion)
    private static final LruCache<String, Integer> STANZA_DEVICE_CACHE = new LruCache<>(4000);
    // "HH:mm|normalizedTextPrefix" -> platform ("Android", "iOS", "Web", "Companion")
    private static final ConcurrentHashMap<String, String> EXACT_LOOKUP = new ConcurrentHashMap<>();
    // "HH:mm" -> latest platform seen at that minute (fallback for media-only bubbles)
    private static final ConcurrentHashMap<String, String> TIME_FALLBACK_LOOKUP = new ConcurrentHashMap<>();

    private static volatile Context appContext;
    private static volatile long lastDbSyncMs = 0L;
    private static volatile String lastXmlStanzaId = "";

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.whatsapp".equals(lpparam.packageName) && !"com.whatsapp.w4b".equals(lpparam.packageName)) {
            return;
        }

        XposedBridge.log("WADeviceBadge: Loaded in " + lpparam.packageName);

        hookApplicationContext();
        hookStanzaAndDatabaseCapture();
        hookTimestampBadgeRenderer();
    }

    private void hookApplicationContext() {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    appContext = (Application) param.thisObject;
                    scheduleDbSync(true);
                }
            });
        } catch (Throwable ignored) {}
    }

    private void hookStanzaAndDatabaseCapture() {
        // 1. Capture live incoming XMPP stanza IDs + JID device suffixes (:1, :2, etc.)
        try {
            XposedBridge.hookAllMethods(XmlPullParser.class, "getAttributeValue", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2) return;
                    String attrName = String.valueOf(param.args[1]);
                    Object res = param.getResult();
                    if (!(res instanceof String)) return;
                    String val = (String) res;

                    if ("id".equals(attrName) && val.length() >= 16 && val.length() <= 36) {
                        lastXmlStanzaId = val;
                    } else if (("from".equals(attrName) || "participant".equals(attrName))
                            && (val.endsWith("@s.whatsapp.net") || val.endsWith("@lid"))) {
                        int devIdx = parseDeviceIndexFromJid(val);
                        if (!lastXmlStanzaId.isEmpty()) {
                            STANZA_DEVICE_CACHE.put(lastXmlStanzaId, devIdx);
                        }
                    }
                }
            });
        } catch (Throwable ignored) {}

        // 2. Capture live message inserts via ContentValues before SQLite commit
        try {
            XposedHelpers.findAndHookMethod(
                    ContentValues.class,
                    "put",
                    String.class,
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            ContentValues cv = (ContentValues) param.thisObject;
                            String key = (String) param.args[0];
                            if ("key_id".equals(key) || "data".equals(key) || "text_data".equals(key)) {
                                inspectContentValues(cv);
                            }
                        }
                    }
            );
        } catch (Throwable ignored) {}
    }

    private static void inspectContentValues(ContentValues cv) {
        if (cv == null || !cv.containsKey("key_id")) return;
        Integer fromMe = cv.getAsInteger("key_from_me");
        if (fromMe != null && fromMe == 1) return;

        String keyId = cv.getAsString("key_id");
        if (keyId == null || keyId.isEmpty()) return;

        int devIdx = 0;
        Integer cachedDev = STANZA_DEVICE_CACHE.get(keyId);
        if (cachedDev != null) {
            devIdx = cachedDev;
        } else {
            String participant = cv.getAsString("remote_resource");
            if (participant == null) participant = cv.getAsString("participant");
            if (participant != null) {
                devIdx = parseDeviceIndexFromJid(participant);
            }
        }

        String platform = classifyPlatform(keyId, devIdx);
        if (platform == null) return;

        Long ts = cv.getAsLong("timestamp");
        if (ts == null || ts <= 0L) ts = System.currentTimeMillis();
        String timeStr = formatTimestamp(ts);

        String text = cv.getAsString("text_data");
        if (text == null) text = cv.getAsString("data");
        registerLookup(timeStr, text, platform);
        scheduleDbSync(false);
    }

    private static void scheduleDbSync(final boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastDbSyncMs) < 3000L) return;
        lastDbSyncMs = now;

        DB_EXECUTOR.execute(() -> {
            Context ctx = appContext;
            if (ctx == null) return;
            File dbFile = ctx.getDatabasePath("msgstore.db");
            if (dbFile == null || !dbFile.exists() || !dbFile.canRead()) return;

            SQLiteDatabase db = null;
            Cursor c = null;
            try {
                db = SQLiteDatabase.openDatabase(
                        dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
                c = db.rawQuery(
                        "SELECT m.key_id, m.timestamp, m.text_data, j.device, j.raw_string " +
                        "FROM message m " +
                        "LEFT JOIN jid j ON m.sender_jid_row_id = j._id " +
                        "WHERE m.key_from_me = 0 AND m.key_id IS NOT NULL " +
                        "ORDER BY m._id DESC LIMIT 1500",
                        null
                );
                while (c.moveToNext()) {
                    String keyId = c.getString(0);
                    long ts = c.getLong(1);
                    String text = c.getString(2);
                    int devCol = c.isNull(3) ? 0 : c.getInt(3);
                    String rawJid = c.getString(4);

                    int devIdx = devCol > 0 ? devCol : parseDeviceIndexFromJid(rawJid);
                    Integer liveDev = STANZA_DEVICE_CACHE.get(keyId);
                    if (liveDev != null && liveDev > 0) {
                        devIdx = liveDev;
                    }

                    String platform = classifyPlatform(keyId, devIdx);
                    if (platform != null && ts > 0L) {
                        registerLookup(formatTimestamp(ts), text, platform);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) try { c.close(); } catch (Throwable ignored) {}
                if (db != null) try { db.close(); } catch (Throwable ignored) {}
            }
        });
    }

    private void hookTimestampBadgeRenderer() {
        try {
            XposedHelpers.findAndHookMethod(
                    TextView.class,
                    "setText",
                    CharSequence.class,
                    TextView.BufferType.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(IN_SPAN_UPDATE.get())) return;
                            if (param.args == null || param.args[0] == null) return;

                            CharSequence rawCs = (CharSequence) param.args[0];
                            String raw = rawCs.toString().trim();
                            if (!TIME_PATTERN.matcher(raw).matches()) return;

                            TextView tv = (TextView) param.thisObject;
                            if (appContext == null && tv.getContext() != null) {
                                appContext = tv.getContext().getApplicationContext();
                                scheduleDbSync(true);
                            }

                            // Skip outgoing bubbles (they contain a status checkmark ImageView next to timestamp)
                            if (isOutgoingTimestampView(tv)) return;

                            String bubbleText = findNearbyBubbleText(tv);
                            String platform = resolvePlatform(raw, bubbleText);
                            if (platform == null) {
                                scheduleDbSync(false);
                                return;
                            }

                            SpannableStringBuilder ssb = new SpannableStringBuilder();
                            ssb.append(platform);
                            ssb.setSpan(new BadgeSpan(platform), 0, platform.length(),
                                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            ssb.append(" ");
                            ssb.append(raw);

                            IN_SPAN_UPDATE.set(Boolean.TRUE);
                            try {
                                param.args[0] = ssb;
                            } finally {
                                IN_SPAN_UPDATE.set(Boolean.FALSE);
                            }
                        }
                    }
            );
        } catch (Throwable ignored) {}
    }

    private static boolean isOutgoingTimestampView(TextView tv) {
        ViewParent parent = tv.getParent();
        if (!(parent instanceof ViewGroup)) return false;
        ViewGroup vg = (ViewGroup) parent;
        if (vg.getChildCount() > 5) return false;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View child = vg.getChildAt(i);
            if (child instanceof ImageView && child.getVisibility() == View.VISIBLE) {
                return true;
            }
        }
        return false;
    }

    private static String findNearbyBubbleText(TextView timeTv) {
        ViewParent p = timeTv.getParent();
        for (int depth = 0; depth < 4 && p instanceof ViewGroup; depth++) {
            ViewGroup vg = (ViewGroup) p;
            String found = extractLongestNonTimeText(vg, timeTv);
            if (!found.isEmpty()) return found;
            p = vg.getParent();
        }
        return "";
    }

    private static String extractLongestNonTimeText(ViewGroup root, TextView exclude) {
        String best = "";
        int count = root.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = root.getChildAt(i);
            if (child == exclude) continue;
            if (child instanceof TextView) {
                CharSequence cs = ((TextView) child).getText();
                if (cs != null) {
                    String s = cs.toString().trim();
                    if (!s.isEmpty() && !TIME_PATTERN.matcher(s).matches() && s.length() > best.length()) {
                        best = s;
                    }
                }
            } else if (child instanceof ViewGroup) {
                String nested = extractLongestNonTimeText((ViewGroup) child, exclude);
                if (nested.length() > best.length()) {
                    best = nested;
                }
            }
        }
        return best;
    }

    private static void registerLookup(String timeStr, String text, String platform) {
        if (timeStr == null || timeStr.isEmpty() || platform == null) return;
        TIME_FALLBACK_LOOKUP.put(timeStr, platform);
        String norm = normalizeTextPrefix(text);
        if (!norm.isEmpty()) {
            EXACT_LOOKUP.put(timeStr + "|" + norm, platform);
        }
    }

    private static String resolvePlatform(String displayedTime, String bubbleText) {
        // Strip seconds if a mod displays HH:mm:ss while DB formats HH:mm
        String shortTime = displayedTime;
        if (displayedTime.matches("^\\d{1,2}:\\d{2}:\\d{2}.*")) {
            shortTime = displayedTime.replaceFirst(":(\\d{2})(?=(\\s?[APap][Mm])?$)", "");
        }

        String norm = normalizeTextPrefix(bubbleText);
        if (!norm.isEmpty()) {
            String exact = EXACT_LOOKUP.get(shortTime + "|" + norm);
            if (exact != null) return exact;
        }
        return TIME_FALLBACK_LOOKUP.get(shortTime);
    }

    private static String normalizeTextPrefix(String text) {
        if (text == null) return "";
        String trimmed = text.trim().replaceAll("\\s+", " ");
        if (trimmed.isEmpty()) return "";
        return trimmed.length() > 32 ? trimmed.substring(0, 32) : trimmed;
    }

    private static String formatTimestamp(long epochMs) {
        Context ctx = appContext;
        boolean is24Hour = ctx == null || DateFormat.is24HourFormat(ctx);
        String pattern = is24Hour ? "HH:mm" : "h:mm a";
        return new SimpleDateFormat(pattern, Locale.getDefault()).format(new Date(epochMs));
    }

    private static int parseDeviceIndexFromJid(String jid) {
        if (jid == null || jid.isEmpty()) return 0;
        int at = jid.indexOf('@');
        String userPart = at > 0 ? jid.substring(0, at) : jid;
        int colon = userPart.indexOf(':');
        if (colon > 0 && colon + 1 < userPart.length()) {
            try {
                return Integer.parseInt(userPart.substring(colon + 1));
            } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    private static String classifyPlatform(String keyId, int deviceIndex) {
        if (keyId == null) return null;
        String id = keyId.trim().toUpperCase(Locale.US);
        if (id.isEmpty()) return null;

        boolean isWebId = id.startsWith("3EB0") || (id.startsWith("3E") && id.length() == 22);
        boolean isIosId = id.startsWith("3A") && id.length() == 20;

        if (isWebId) {
            return "Web";
        }
        if (deviceIndex > 0) {
            return "Companion";
        }
        if (isIosId) {
            return "iOS";
        }
        return "Android";
    }

    private static final class BadgeSpan extends ReplacementSpan {
        private final String label;
        private final int bgColor;
        private final int fgColor;

        BadgeSpan(String label) {
            this.label = label;
            switch (label) {
                case "iOS":
                    this.bgColor = Color.parseColor("#1A2E44");
                    this.fgColor = Color.parseColor("#53BDEB");
                    break;
                case "Web":
                    this.bgColor = Color.parseColor("#3D2A14");
                    this.fgColor = Color.parseColor("#FFB74D");
                    break;
                case "Companion":
                    this.bgColor = Color.parseColor("#2E1E42");
                    this.fgColor = Color.parseColor("#C792EA");
                    break;
                default: // Android
                    this.bgColor = Color.parseColor("#1B3B2B");
                    this.fgColor = Color.parseColor("#25D366");
                    break;
            }
        }

        @Override
        public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            Paint badgePaint = createBadgePaint(paint);
            float padH = paint.getTextSize() * 0.42f;
            return Math.round(badgePaint.measureText(label) + (padH * 2f));
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end,
                         float x, int top, int y, int bottom, Paint paint) {
            Paint badgePaint = createBadgePaint(paint);
            float padH = paint.getTextSize() * 0.42f;
            float width = badgePaint.measureText(label) + (padH * 2f);

            Paint.FontMetrics fm = badgePaint.getFontMetrics();
            float pillTop = y + fm.ascent - (paint.getTextSize() * 0.08f);
            float pillBottom = y + fm.descent + (paint.getTextSize() * 0.08f);
            float radius = (pillBottom - pillTop) * 0.35f;

            int oldColor = paint.getColor();
            Paint.Style oldStyle = paint.getStyle();

            paint.setColor(bgColor);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRoundRect(new RectF(x, pillTop, x + width, pillBottom), radius, radius, paint);

            badgePaint.setColor(fgColor);
            canvas.drawText(label, x + padH, y, badgePaint);

            paint.setColor(oldColor);
            paint.setStyle(oldStyle);
        }

        private Paint createBadgePaint(Paint base) {
            Paint p = new Paint(base);
            p.setTextSize(base.getTextSize() * 0.80f);
            p.setFakeBoldText(true);
            return p;
        }
    }
}
