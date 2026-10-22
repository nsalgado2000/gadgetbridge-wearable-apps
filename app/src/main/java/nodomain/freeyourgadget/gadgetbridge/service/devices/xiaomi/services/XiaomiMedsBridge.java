/*  This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.services;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.XiaomiSupport;

/**
 * Medicine reminders for the "Remédios" quick app: fires at fixed daily times, opens the
 * app on the watch and keeps reminding until the dose is marked as taken or skipped.
 */
public class XiaomiMedsBridge {
    private static final Logger LOG = LoggerFactory.getLogger(XiaomiMedsBridge.class);

    public static final String PACKAGE = "com.nsalgado.remedios";
    public static final int SLOTS = 5;

    public static final String PREF_NAME_PREFIX = "med_name_";
    public static final String PREF_TIME_PREFIX = "med_time_";
    public static final String[] DEFAULT_NAMES = {"Pré-treino", "Vitamina D (2 gotas)", "Magnésio (2 comprimidos)", "", ""};
    public static final String[] DEFAULT_TIMES = {"08:30", "08:30", "22:30", "", ""};

    private static final String ACTION_ALARM = "nodomain.freeyourgadget.gadgetbridge.xiaomi.MEDS_ALARM";
    private static final String EXTRA_SLOT = "slot";
    private static final int REQUEST_CODE_BASE = 7300;

    private static final long REMIND_INTERVAL_MS = 10 * 60 * 1000L;
    private static final int MAX_REMINDERS = 3;
    private static final long SNOOZE_MS = 15 * 60 * 1000L;
    private static final int HISTORY_DAYS = 30;

    private static final String STATUS_PENDING = "pending";
    private static final String STATUS_TAKEN = "taken";
    private static final String STATUS_SKIPPED = "skipped";

    private final XiaomiSupport support;
    private final XiaomiRpkService rpkService;
    private final Handler handler = new Handler(Looper.getMainLooper());
    // Tokens to cancel pending reminders of each slot
    private final Object[] slotTokens = new Object[SLOTS];

    // date (yyyy-MM-dd) -> slot -> {status, at}
    private JSONObject history = new JSONObject();
    private boolean registered = false;

    private final BroadcastReceiver alarmReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(final Context context, final Intent intent) {
            onAlarm(intent.getIntExtra(EXTRA_SLOT, -1));
        }
    };

    private final SharedPreferences.OnSharedPreferenceChangeListener prefsListener = (prefs, key) -> {
        if (key != null && (key.startsWith(PREF_NAME_PREFIX) || key.startsWith(PREF_TIME_PREFIX))) {
            LOG.debug("Medicine reminders changed, rescheduling");
            scheduleAll();
        }
    };

    public XiaomiMedsBridge(final XiaomiSupport support, final XiaomiRpkService rpkService) {
        this.support = support;
        this.rpkService = rpkService;
        for (int i = 0; i < SLOTS; i++) {
            slotTokens[i] = new Object();
        }
    }

    public void initialize() {
        if (!registered) {
            loadHistory();
            ContextCompat.registerReceiver(
                    getContext(),
                    alarmReceiver,
                    new IntentFilter(ACTION_ALARM),
                    ContextCompat.RECEIVER_NOT_EXPORTED
            );
            prefs().registerOnSharedPreferenceChangeListener(prefsListener);
            registered = true;
        }
        scheduleAll();
    }

    public void dispose() {
        if (!registered) {
            return;
        }
        try {
            getContext().unregisterReceiver(alarmReceiver);
        } catch (final IllegalArgumentException ignored) {
            // not registered
        }
        prefs().unregisterOnSharedPreferenceChangeListener(prefsListener);
        handler.removeCallbacksAndMessages(null);
        registered = false;
    }

    private Context getContext() {
        return support.getContext();
    }

    private SharedPreferences prefs() {
        return GBApplication.getDeviceSpecificSharedPrefs(support.getDevice().getAddress());
    }

    private String slotName(final int slot) {
        return prefs().getString(PREF_NAME_PREFIX + (slot + 1), DEFAULT_NAMES[slot]).trim();
    }

    /** Returns {hour, minute}, or null if the slot has no valid time. */
    private int[] slotTime(final int slot) {
        final String value = prefs().getString(PREF_TIME_PREFIX + (slot + 1), DEFAULT_TIMES[slot]).trim();
        final String[] parts = value.split("[:h]");
        if (parts.length != 2) {
            return null;
        }
        try {
            final int hour = Integer.parseInt(parts[0].trim());
            final int minute = Integer.parseInt(parts[1].trim());
            if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
                return null;
            }
            return new int[]{hour, minute};
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    private boolean isActive(final int slot) {
        return !slotName(slot).isEmpty() && slotTime(slot) != null;
    }

    private static String formatTime(final int[] time) {
        return String.format(Locale.ROOT, "%02d:%02d", time[0], time[1]);
    }

    private PendingIntent alarmIntent(final int slot) {
        final Intent intent = new Intent(ACTION_ALARM)
                .setPackage(getContext().getPackageName())
                .putExtra(EXTRA_SLOT, slot);
        return PendingIntent.getBroadcast(
                getContext(),
                REQUEST_CODE_BASE + slot,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    public void scheduleAll() {
        final AlarmManager alarmManager = (AlarmManager) getContext().getSystemService(Context.ALARM_SERVICE);
        for (int slot = 0; slot < SLOTS; slot++) {
            alarmManager.cancel(alarmIntent(slot));
            if (isActive(slot)) {
                schedule(alarmManager, slot);
            }
        }
    }

    private void schedule(final AlarmManager alarmManager, final int slot) {
        final int[] time = slotTime(slot);
        final Calendar next = Calendar.getInstance();
        next.set(Calendar.HOUR_OF_DAY, time[0]);
        next.set(Calendar.MINUTE, time[1]);
        next.set(Calendar.SECOND, 0);
        next.set(Calendar.MILLISECOND, 0);
        if (next.getTimeInMillis() <= System.currentTimeMillis()) {
            next.add(Calendar.DAY_OF_MONTH, 1);
        }

        final boolean exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms();
        if (exact) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.getTimeInMillis(), alarmIntent(slot));
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.getTimeInMillis(), alarmIntent(slot));
        }
        LOG.debug("Medicine {} scheduled for {} (exact={})", slotName(slot), next.getTime(), exact);
    }

    private void onAlarm(final int slot) {
        if (slot < 0 || slot >= SLOTS) {
            return;
        }
        LOG.debug("Medicine alarm for {}", slotName(slot));
        // schedule tomorrow before anything else
        schedule((AlarmManager) getContext().getSystemService(Context.ALARM_SERVICE), slot);

        if (!isActive(slot)) {
            return;
        }
        if (getStatus(slot) == null) {
            setStatus(slot, STATUS_PENDING);
        }
        remind(slot, 0);
    }

    private void remind(final int slot, final int attempt) {
        final String status = getStatus(slot);
        if (STATUS_TAKEN.equals(status) || STATUS_SKIPPED.equals(status)) {
            return;
        }

        try {
            rpkService.launchApp(PACKAGE, "pages/index");
            sendJson(new JSONObject()
                    .put("type", "due")
                    .put("slot", slot)
                    .put("name", slotName(slot))
                    .put("time", formatTime(slotTime(slot))));
        } catch (final JSONException e) {
            LOG.error("Failed to build medicine reminder", e);
        }

        if (attempt + 1 < MAX_REMINDERS) {
            handler.postAtTime(() -> remind(slot, attempt + 1), slotTokens[slot],
                    android.os.SystemClock.uptimeMillis() + REMIND_INTERVAL_MS);
        }
    }

    public void handleMessage(final String text) {
        try {
            final JSONObject json = new JSONObject(text);
            final String type = json.optString("type");
            if ("sync".equals(type)) {
                sendToday();
                return;
            }

            final int slot = json.optInt("slot", -1);
            if (slot < 0 || slot >= SLOTS) {
                LOG.warn("Invalid medicine message: {}", text);
                return;
            }
            handler.removeCallbacksAndMessages(slotTokens[slot]);

            switch (type) {
                case "taken":
                    setStatus(slot, STATUS_TAKEN);
                    break;
                case "skip":
                    setStatus(slot, STATUS_SKIPPED);
                    break;
                case "snooze":
                    handler.postAtTime(() -> remind(slot, 0), slotTokens[slot],
                            android.os.SystemClock.uptimeMillis() + SNOOZE_MS);
                    break;
                default:
                    LOG.warn("Unknown medicine message: {}", text);
                    return;
            }
            sendToday();
        } catch (final JSONException e) {
            LOG.warn("Invalid medicine message: {}", text, e);
        }
    }

    private void sendToday() throws JSONException {
        final JSONObject today = history.optJSONObject(today());
        final JSONArray items = new JSONArray();
        for (int slot = 0; slot < SLOTS; slot++) {
            if (!isActive(slot)) {
                continue;
            }
            final JSONObject entry = today == null ? null : today.optJSONObject(String.valueOf(slot));
            items.put(new JSONObject()
                    .put("slot", slot)
                    .put("name", slotName(slot))
                    .put("time", formatTime(slotTime(slot)))
                    .put("status", entry == null ? "" : entry.optString("status"))
                    .put("at", entry == null ? "" : entry.optString("at")));
        }
        sendJson(new JSONObject().put("type", "today").put("items", items));
    }

    private void sendJson(final JSONObject json) {
        rpkService.sendAppMessage(PACKAGE, json.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
    }

    private String getStatus(final int slot) {
        final JSONObject today = history.optJSONObject(today());
        if (today == null) {
            return null;
        }
        final JSONObject entry = today.optJSONObject(String.valueOf(slot));
        return entry == null ? null : entry.optString("status");
    }

    private void setStatus(final int slot, final String status) {
        try {
            JSONObject today = history.optJSONObject(today());
            if (today == null) {
                today = new JSONObject();
                history.put(today(), today);
            }
            today.put(String.valueOf(slot), new JSONObject()
                    .put("name", slotName(slot))
                    .put("status", status)
                    .put("at", new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date())));
            pruneHistory();
            saveHistory();
        } catch (final JSONException e) {
            LOG.error("Failed to update medicine history", e);
        }
    }

    private void pruneHistory() {
        final Calendar cutoff = Calendar.getInstance();
        cutoff.add(Calendar.DAY_OF_MONTH, -HISTORY_DAYS);
        final String cutoffDate = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(cutoff.getTime());
        final Iterator<String> keys = history.keys();
        while (keys.hasNext()) {
            if (keys.next().compareTo(cutoffDate) < 0) {
                keys.remove();
            }
        }
    }

    private File historyFile() {
        return new File(getContext().getFilesDir(), "meds_history.json");
    }

    private void loadHistory() {
        final File file = historyFile();
        if (!file.exists()) {
            return;
        }
        try {
            history = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (final JSONException | IOException e) {
            LOG.error("Failed to load medicine history", e);
        }
    }

    private void saveHistory() {
        try {
            Files.write(historyFile().toPath(), history.toString().getBytes(StandardCharsets.UTF_8));
        } catch (final IOException e) {
            LOG.error("Failed to save medicine history", e);
        }
    }
}
