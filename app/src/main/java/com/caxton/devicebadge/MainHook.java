package com.caxton.devicebadge;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.database.AbstractCursor;
import android.database.Cursor;
import android.database.CursorWrapper;
import android.database.sqlite.SQLiteProgram;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.CharacterStyle;
import android.text.style.RelativeSizeSpan;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final String ICON_ANDROID = "\uD83E\uDD16";   // 🤖
    private static final String ICON_IOS = "\uD83C\uDF4E";       // 🍎
    private static final String ICON_WEB = "\uD83C\uDF10";       // 🌐
    private static final String ICON_COMPANION = "\uD83D\uDD17"; // 🔗

    private static final Pattern TIME_PATTERN =
            Pattern.compile("(\\d{1,2}:\\d{2}(?::\\d{2})?(?:[\\s\\u00A0\\u202F]?[APap][Mm])?)$");

    private static final ThreadLocal<Boolean> IN_SPAN_UPDATE = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final ThreadLocal<Boolean> IN_CURSOR_READ = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    // jid_row_id -> deviceIndex (0 = primary phone, 1..4 = linked companion)
    private static final ConcurrentHashMap<Long, Integer> JID_DEVICE_MAP = new ConcurrentHashMap<>();
    // key_id -> deviceIndex
    private static final LruCache<String, Integer> STANZA_DEVICE_CACHE = new LruCache<>(4000);
    // "normalizedTime|textPrefix" -> Unicode icon
    private static final ConcurrentHashMap<String, String> EXACT_LOOKUP = new ConcurrentHashMap<>();
    // "normalizedTime" -> Unicode icon (fallback for media/sticker/voice bubbles without text)
    private static final ConcurrentHashMap<String, String> TIME_FALLBACK_LOOKUP = new ConcurrentHashMap<>();
    // Timestamp TextViews waiting for async Cursor rows to finish binding
    private static final Map<TextView, String> PENDING_VIEWS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static volatile Context appContext;
    private static volatile boolean loggedFirstCapture = false;
    private static volatile boolean loggedFirstTimeMatch = false;
    private static volatile boolean loggedFirstBadge = false;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.whatsapp".equals(lpparam.packageName) && !"com.whatsapp.w4b".equals(lpparam.packageName)) {
            return;
        }

        XposedBridge.log("WADeviceBadge: Active in " + lpparam.packageName);

        hookAllCursorImplementations();
        hookSqliteStatementBinds();
        hookTimestampBadgeRenderer();
    }

    private void hookAllCursorImplementations() {
        XC_MethodHook cursorMoveHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(IN_CURSOR_READ.get())) return;
                if (!Boolean.TRUE.equals(param.getResult())) return;
                if (!(param.thisObject instanceof Cursor)) return;

                IN_CURSOR_READ.set(Boolean.TRUE);
                try {
                    Cursor c = (Cursor) param.thisObject;
                    int colKeyId = c.getColumnIndex("key_id");
                    if (colKeyId >= 0) {
                        readMessageRow(c, colKeyId);
                        return;
                    }

                    int colDevice = c.getColumnIndex("device");
                    int colServer = c.getColumnIndex("server");
                    if (colDevice >= 0 && colServer >= 0) {
                        readJidRow(c, colDevice);
                    }
                } catch (Throwable ignored) {
                } finally {
                    IN_CURSOR_READ.set(Boolean.FALSE);
                }
            }
        };

        try {
            XposedHelpers.findAndHookMethod(AbstractCursor.class, "moveToPosition", int.class, cursorMoveHook);
        } catch (Throwable t) {
            XposedBridge.log("WADeviceBadge: AbstractCursor hook error: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(CursorWrapper.class, "moveToPosition", int.class, cursorMoveHook);
        } catch (Throwable t) {
            XposedBridge.log("WADeviceBadge: CursorWrapper hook error: " + t);
        }
    }

    private void hookSqliteStatementBinds() {
        try {
            XposedHelpers.findAndHookMethod(
                    SQLiteProgram.class,
                    "bindString",
                    int.class,
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length < 2 || param.args[1] == null) return;
                            String val = (String) param.args[1];

                            if ((val.endsWith("@s.whatsapp.net") || val.endsWith("@lid")) && val.indexOf(':') > 0) {
                                int dev = parseDeviceIndexFromJid(val);
                                if (dev > 0) {
                                    STANZA_DEVICE_CACHE.put("LAST_SEEN_DEV", dev);
                                }
                                return;
                            }

                            if (looksLikeMessageKeyId(val)) {
                                int devIdx = 0;
                                Integer recentDev = STANZA_DEVICE_CACHE.get("LAST_SEEN_DEV");
                                if (recentDev != null && recentDev > 0) {
                                    devIdx = recentDev;
                                    STANZA_DEVICE_CACHE.remove("LAST_SEEN_DEV");
                                }
                                String icon = classifyPlatformIcon(val, devIdx);
                                if (icon != null) {
                                    registerLookup(System.currentTimeMillis(), null, icon);
                                    refreshPendingViews();
                                }
                            }
                        }
                    }
            );
        } catch (Throwable ignored) {}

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
                            if (!cv.containsKey("key_id")) return;
                            Integer fromMe = cv.getAsInteger("key_from_me");
                            if (fromMe != null && fromMe == 1) return;

                            String keyId = cv.getAsString("key_id");
                            if (keyId == null || keyId.isEmpty()) return;

                            int devIdx = 0;
                            Integer cached = STANZA_DEVICE_CACHE.get(keyId);
                            if (cached != null) devIdx = cached;

                            String icon = classifyPlatformIcon(keyId, devIdx);
                            Long ts = cv.getAsLong("timestamp");
                            if (icon != null && ts != null && ts > 0L) {
                                String txt = cv.getAsString("text_data");
                                registerLookup(ts, txt, icon);
                                refreshPendingViews();
                            }
                        }
                    }
            );
        } catch (Throwable ignored) {}
    }

    private static void readJidRow(Cursor c, int colDevice) {
        int colId = c.getColumnIndex("_id");
        if (colId < 0 || c.isNull(colId)) return;
        long rowId = c.getLong(colId);
        int dev = c.isNull(colDevice) ? 0 : c.getInt(colDevice);

        if (dev == 0) {
            int colRaw = c.getColumnIndex("raw_string");
            if (colRaw >= 0 && !c.isNull(colRaw)) {
                dev = parseDeviceIndexFromJid(c.getString(colRaw));
            }
        }
        JID_DEVICE_MAP.put(rowId, dev);
    }

    private static void readMessageRow(Cursor c, int colKeyId) {
        if (c.isNull(colKeyId)) return;
        String keyId = c.getString(colKeyId);
        if (keyId == null || keyId.isEmpty()) return;

        int colFromMe = c.getColumnIndex("from_me");
        if (colFromMe < 0) colFromMe = c.getColumnIndex("key_from_me");
        if (colFromMe >= 0 && !c.isNull(colFromMe) && c.getInt(colFromMe) == 1) {
            return;
        }

        int devIdx = 0;
        Integer liveDev = STANZA_DEVICE_CACHE.get(keyId);
        if (liveDev != null) {
            devIdx = liveDev;
        }

        if (devIdx == 0) {
            int colDev = c.getColumnIndex("device");
            if (colDev >= 0 && !c.isNull(colDev)) {
                devIdx = c.getInt(colDev);
            }
        }

        if (devIdx == 0) {
            int colSenderJidRow = c.getColumnIndex("sender_jid_row_id");
            if (colSenderJidRow >= 0 && !c.isNull(colSenderJidRow)) {
                Integer mapped = JID_DEVICE_MAP.get(c.getLong(colSenderJidRow));
                if (mapped != null) devIdx = mapped;
            }
        }

        if (devIdx == 0) {
            int colRawJid = c.getColumnIndex("raw_string");
            if (colRawJid >= 0 && !c.isNull(colRawJid)) {
                devIdx = parseDeviceIndexFromJid(c.getString(colRawJid));
            }
        }

        String icon = classifyPlatformIcon(keyId, devIdx);
        if (icon == null) return;

        int colTs = c.getColumnIndex("timestamp");
        long ts = (colTs >= 0 && !c.isNull(colTs)) ? c.getLong(colTs) : 0L;
        if (ts <= 0L) return;
        if (ts < 100000000000L) ts *= 1000L;

        int colText = c.getColumnIndex("text_data");
        if (colText < 0) colText = c.getColumnIndex("data");
        String text = (colText >= 0 && !c.isNull(colText)) ? c.getString(colText) : null;

        if (!loggedFirstCapture) {
            loggedFirstCapture = true;
            XposedBridge.log("WADeviceBadge: Captured DB row key_id=" + keyId + " dev=" + devIdx + " -> " + icon);
        }

        registerLookup(ts, text, icon);
        refreshPendingViews();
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
                            if (isAlreadyBadged(rawCs)) return;

                            String fullStr = rawCs.toString().trim();
                            if (fullStr.length() > 24) return;

                            Matcher m = TIME_PATTERN.matcher(fullStr);
                            if (!m.find()) return;
                            String rawTime = m.group(1);

                            TextView tv = (TextView) param.thisObject;
                            if (appContext == null && tv.getContext() != null) {
                                appContext = tv.getContext().getApplicationContext();
                            }

                            if (isHomeOrNonChatTimestamp(tv)) return;
                            if (isOutgoingStatusContainer(tv)) return;

                            if (!loggedFirstTimeMatch) {
                                loggedFirstTimeMatch = true;
                                XposedBridge.log("WADeviceBadge: Matched chat bubble timestamp '" + fullStr + "'");
                            }

                            String bubbleText = findNearbyBubbleText(tv);
                            String icon = resolvePlatformIcon(rawTime, bubbleText);
                            if (icon == null) {
                                PENDING_VIEWS.put(tv, fullStr);
                                return;
                            }

                            PENDING_VIEWS.remove(tv);
                            SpannableStringBuilder ssb = buildIconTimestamp(icon, fullStr);

                            IN_SPAN_UPDATE.set(Boolean.TRUE);
                            try {
                                param.args[0] = ssb;
                                if (!loggedFirstBadge) {
                                    loggedFirstBadge = true;
                                    XposedBridge.log("WADeviceBadge: Rendered icon [" + icon + "] on '" + fullStr + "'");
                                }
                            } finally {
                                IN_SPAN_UPDATE.set(Boolean.FALSE);
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log("WADeviceBadge: TextView hook error: " + t);
        }
    }

    /**
     * Skips timestamps on the Home screen tabs (Chats list, Groups list, Updates/Statuses,
     * Channels, Calls) so icons only render inside private and group chat message bubbles.
     */
    private static boolean isHomeOrNonChatTimestamp(TextView tv) {
        if (tv == null) return true;

        // 1. Check the TextView's own XML resource name
        try {
            int id = tv.getId();
            if (id != View.NO_ID && tv.getResources() != null) {
                String entry = tv.getResources().getResourceEntryName(id).toLowerCase(Locale.US);
                if (entry.contains("conversations_row")
                        || entry.contains("status_date")
                        || entry.contains("subtitle")
                        || entry.contains("sub_title")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}

        // 2. Check Activity class name (HomeActivity hosts Chats, Groups, Updates, Calls)
        Context ctx = tv.getContext();
        int guard = 0;
        while (ctx instanceof ContextWrapper && guard < 10) {
            if (ctx instanceof Activity) {
                String actName = ctx.getClass().getName().toLowerCase(Locale.US);
                if (actName.contains("homeactivity")
                        || actName.endsWith(".main")
                        || actName.contains("statusplayback")
                        || actName.contains("archivedconversations")
                        || actName.contains("starredmessages")) {
                    return true;
                }
                break;
            }
            ctx = ((ContextWrapper) ctx).getBaseContext();
            guard++;
        }

        // 3. Check immediate row parents for Home-list avatar/unread-counter views
        ViewParent p = tv.getParent();
        for (int depth = 0; depth < 3 && p instanceof ViewGroup; depth++) {
            ViewGroup vg = (ViewGroup) p;
            if (containsHomeListRowView(vg, 0)) {
                return true;
            }
            p = vg.getParent();
        }

        return false;
    }

    private static boolean containsHomeListRowView(ViewGroup vg, int depth) {
        if (vg == null || depth > 2) return false;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View child = vg.getChildAt(i);
            try {
                int id = child.getId();
                if (id != View.NO_ID && child.getResources() != null) {
                    String entry = child.getResources().getResourceEntryName(id).toLowerCase(Locale.US);
                    if ("contact_photo".equals(entry)
                            || "conversations_row_message_count".equals(entry)
                            || "conversations_row_date".equals(entry)) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {}
            if (child instanceof ViewGroup && containsHomeListRowView((ViewGroup) child, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAlreadyBadged(CharSequence cs) {
        if (cs == null) return false;
        if (cs instanceof Spanned
                && ((Spanned) cs).getSpans(0, cs.length(), BadgeMarkerSpan.class).length > 0) {
            return true;
        }
        String s = cs.toString();
        return s.contains(ICON_ANDROID) || s.contains(ICON_IOS)
                || s.contains(ICON_WEB) || s.contains(ICON_COMPANION);
    }

    private static void refreshPendingViews() {
        if (PENDING_VIEWS.isEmpty()) return;
        final TextView[] snapshot;
        synchronized (PENDING_VIEWS) {
            snapshot = PENDING_VIEWS.keySet().toArray(new TextView[0]);
        }

        for (final TextView tv : snapshot) {
            if (tv == null) continue;
            final String fullTimeText = PENDING_VIEWS.get(tv);
            if (fullTimeText == null) continue;

            tv.post(() -> {
                if (isAlreadyBadged(tv.getText())
                        || isHomeOrNonChatTimestamp(tv)
                        || isOutgoingStatusContainer(tv)) {
                    PENDING_VIEWS.remove(tv);
                    return;
                }
                Matcher m = TIME_PATTERN.matcher(fullTimeText);
                String rawTime = m.find() ? m.group(1) : fullTimeText;
                String bubbleText = findNearbyBubbleText(tv);
                String icon = resolvePlatformIcon(rawTime, bubbleText);
                if (icon != null) {
                    PENDING_VIEWS.remove(tv);
                    IN_SPAN_UPDATE.set(Boolean.TRUE);
                    try {
                        tv.setText(buildIconTimestamp(icon, fullTimeText));
                    } finally {
                        IN_SPAN_UPDATE.set(Boolean.FALSE);
                    }
                }
            });
        }
    }

    private static SpannableStringBuilder buildIconTimestamp(String icon, String rawTime) {
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        ssb.append(icon);
        ssb.setSpan(new RelativeSizeSpan(0.88f), 0, icon.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ssb.setSpan(new BadgeMarkerSpan(), 0, icon.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ssb.append(" ");
        ssb.append(rawTime);
        return ssb;
    }

    private static boolean isOutgoingStatusContainer(TextView tv) {
        ViewParent parent = tv.getParent();
        if (!(parent instanceof ViewGroup)) return false;
        ViewGroup vg = (ViewGroup) parent;
        int count = vg.getChildCount();
        if (count > 7) return false;

        int tvIndex = vg.indexOfChild(tv);
        for (int i = 0; i < count; i++) {
            View child = vg.getChildAt(i);
            if (child instanceof ImageView && child.getVisibility() == View.VISIBLE) {
                CharSequence desc = child.getContentDescription();
                if (desc != null) {
                    String low = desc.toString().toLowerCase(Locale.US);
                    if (low.contains("sent") || low.contains("delivered")
                            || low.contains("read") || low.contains("pending")
                            || low.contains("waiting") || low.contains("clock")) {
                        return true;
                    }
                }
                if (tvIndex >= 0 && i > tvIndex) {
                    return true;
                }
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

    private static void registerLookup(long epochMs, String text, String icon) {
        String normText = normalizeTextPrefix(text);
        String[] candidates = new String[]{
                normalizeTimeKey(new SimpleDateFormat("HH:mm", Locale.US).format(new Date(epochMs))),
                normalizeTimeKey(new SimpleDateFormat("h:mm a", Locale.US).format(new Date(epochMs)))
        };

        for (String tKey : candidates) {
            if (tKey.isEmpty()) continue;
            TIME_FALLBACK_LOOKUP.put(tKey, icon);
            if (!normText.isEmpty()) {
                EXACT_LOOKUP.put(tKey + "|" + normText, icon);
            }
        }
    }

    private static String resolvePlatformIcon(String displayedTime, String bubbleText) {
        String tKey = normalizeTimeKey(displayedTime);
        if (tKey.isEmpty()) return null;

        String norm = normalizeTextPrefix(bubbleText);
        if (!norm.isEmpty()) {
            String exact = EXACT_LOOKUP.get(tKey + "|" + norm);
            if (exact != null) return exact;
        }
        return TIME_FALLBACK_LOOKUP.get(tKey);
    }

    private static String normalizeTimeKey(String rawTime) {
        if (rawTime == null) return "";
        String clean = rawTime.replace('\u202F', ' ').replace('\u00A0', ' ').trim();
        clean = clean.replaceFirst("^(\\d{1,2}:\\d{2}):\\d{2}", "$1");
        return clean.toUpperCase(Locale.US);
    }

    private static String normalizeTextPrefix(String text) {
        if (text == null) return "";
        String trimmed = text.trim().replaceAll("\\s+", " ");
        if (trimmed.isEmpty()) return "";
        return trimmed.length() > 32 ? trimmed.substring(0, 32) : trimmed;
    }

    private static boolean looksLikeMessageKeyId(String s) {
        int len = s.length();
        if (len != 20 && len != 22 && len != 32) return false;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            boolean isHex = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F');
            if (!isHex) return false;
        }
        return true;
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

    private static String classifyPlatformIcon(String keyId, int deviceIndex) {
        if (keyId == null) return null;
        String id = keyId.trim().toUpperCase(Locale.US);
        if (id.isEmpty()) return null;

        boolean isWebId = id.startsWith("3EB0") || (id.startsWith("3E") && id.length() == 22);
        boolean isIosId = id.startsWith("3A") && id.length() == 20;

        if (isWebId) {
            return ICON_WEB;
        }
        if (deviceIndex > 0) {
            return ICON_COMPANION;
        }
        if (isIosId) {
            return ICON_IOS;
        }
        return ICON_ANDROID;
    }

    private static final class BadgeMarkerSpan extends CharacterStyle {
        @Override
        public void updateDrawState(TextPaint tp) {}
    }
}
