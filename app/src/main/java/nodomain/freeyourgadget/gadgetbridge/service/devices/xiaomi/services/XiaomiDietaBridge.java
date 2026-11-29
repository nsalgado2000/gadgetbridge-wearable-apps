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
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.XiaomiSupport;

/**
 * Meal plan for the "Dieta" quick app: a daily calorie goal and fixed meals, each with a time and
 * planned calories. The watch marks meals as eaten (with the calories actually eaten) or skipped,
 * and adds free calories outside the plan. Optional reminders open the app at meal times.
 */
public class XiaomiDietaBridge {
    private static final Logger LOG = LoggerFactory.getLogger(XiaomiDietaBridge.class);

    public static final String PACKAGE = "com.nsalgado.dieta";
    public static final int SLOTS = 6;

    public static final String PREF_PREFIX = "dieta_";
    public static final String PREF_GOAL = "dieta_goal";
    public static final String PREF_REMINDERS = "dieta_reminders";
    public static final String PREF_NAME_PREFIX = "dieta_meal_name_";
    public static final String PREF_TIME_PREFIX = "dieta_meal_time_";
    public static final String PREF_KCAL_PREFIX = "dieta_meal_kcal_";
    public static final int MAX_FOODS = 10;
    public static final String DEFAULT_GOAL = "2000";
    public static final String[] DEFAULT_NAMES = {"Café da manhã", "Lanche da manhã", "Almoço", "Lanche da tarde", "Jantar", ""};
    public static final String[] DEFAULT_TIMES = {"07:30", "10:00", "12:30", "16:00", "19:30", ""};
    public static final String[] DEFAULT_KCAL = {"400", "200", "700", "250", "450", ""};

    private static final String ACTION_ALARM = "nodomain.freeyourgadget.gadgetbridge.xiaomi.DIETA_ALARM";
    private static final String EXTRA_SLOT = "slot";
    private static final int REQUEST_CODE_BASE = 7400;

    private static final long REMIND_INTERVAL_MS = 15 * 60 * 1000L;
    private static final int MAX_REMINDERS = 2;
    private static final long SNOOZE_MS = 15 * 60 * 1000L;
    private static final int HISTORY_DAYS = 400;
    private static final int MAX_FREE_KCAL = 5000;

    private static final String STATUS_PENDING = "pending";
    private static final String STATUS_EATEN = "eaten";
    private static final String STATUS_SKIPPED = "skipped";

    private static final String HISTORY_FILE = "dieta_history.json";

    private final XiaomiSupport support;
    private final XiaomiRpkService rpkService;
    private final Handler handler = new Handler(Looper.getMainLooper());
    // Tokens to cancel pending reminders of each slot
    private final Object[] slotTokens = new Object[SLOTS];

    // date (yyyy-MM-dd) -> {goal, meals: {slot: {name, planned, kcal, status, at}}, free: [{id, kcal, at}]}
    private JSONObject history = new JSONObject();
    private boolean registered = false;

    private final BroadcastReceiver alarmReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(final Context context, final Intent intent) {
            onAlarm(intent.getIntExtra(EXTRA_SLOT, -1));
        }
    };

    private final SharedPreferences.OnSharedPreferenceChangeListener prefsListener = (prefs, key) -> {
        if (key != null && key.startsWith(PREF_PREFIX)) {
            LOG.debug("Diet plan changed, rescheduling");
            scheduleAll();
            sendToday();
        }
    };

    public XiaomiDietaBridge(final XiaomiSupport support, final XiaomiRpkService rpkService) {
        this.support = support;
        this.rpkService = rpkService;
        for (int i = 0; i < SLOTS; i++) {
            slotTokens[i] = new Object();
        }
    }

    public void initialize() {
        if (!registered) {
            history = loadHistory(getContext());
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

    private static int parseKcal(final String value, final int fallback) {
        try {
            return Math.max(0, Integer.parseInt(value.trim()));
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }

    private int goal() {
        return parseKcal(prefs().getString(PREF_GOAL, DEFAULT_GOAL), 2000);
    }

    private String slotName(final int slot) {
        return prefs().getString(PREF_NAME_PREFIX + (slot + 1), DEFAULT_NAMES[slot]).trim();
    }

    /** Planned calories: the sum of the foods' calories, or the meal's own value if no food has any. */
    private int slotKcal(final int slot) {
        int sum = 0;
        final JSONArray foods = slotFoods(slot);
        for (int i = 0; i < foods.length(); i++) {
            sum += foods.optJSONObject(i).optInt("kcal");
        }
        return sum > 0 ? sum : parseKcal(prefs().getString(PREF_KCAL_PREFIX + (slot + 1), DEFAULT_KCAL[slot]), 0);
    }

    /** Short lines for the watch: "Arroz · 150 g". */
    private JSONArray foodLabels(final int slot) {
        final JSONArray labels = new JSONArray();
        final JSONArray foods = slotFoods(slot);
        for (int i = 0; i < foods.length(); i++) {
            final JSONObject food = foods.optJSONObject(i);
            final int grams = food.optInt("grams");
            labels.put(food.optString("name") + (grams > 0 ? " · " + grams + " g" : ""));
        }
        return labels;
    }

    /** The meal's foods in the order they were added: [{name, grams, kcal}]. */
    private JSONArray slotFoods(final int slot) {
        final JSONArray foods = new JSONArray();
        final String prefix = PREF_PREFIX + "meal_" + (slot + 1) + "_food_";
        for (final String id : prefs().getString(PREF_PREFIX + "meal_" + (slot + 1) + "_foods", "").split(",")) {
            if (id.trim().isEmpty()) {
                continue;
            }
            final String name = prefs().getString(prefix + id.trim() + "_name", "").trim();
            if (name.isEmpty()) {
                continue;
            }
            try {
                foods.put(new JSONObject()
                        .put("name", name)
                        .put("grams", parseKcal(prefs().getString(prefix + id.trim() + "_grams", ""), 0))
                        .put("kcal", parseKcal(prefs().getString(prefix + id.trim() + "_kcal", ""), 0)));
            } catch (final JSONException e) {
                LOG.error("Failed to read food", e);
            }
        }
        return foods;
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

    // a meal only needs a name; the time is optional and only used for ordering and reminders
    private boolean isActive(final int slot) {
        return !slotName(slot).isEmpty();
    }

    private static String formatTime(final int[] time) {
        return time == null ? "" : String.format(Locale.ROOT, "%02d:%02d", time[0], time[1]);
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
        final boolean reminders = prefs().getBoolean(PREF_REMINDERS, true);
        for (int slot = 0; slot < SLOTS; slot++) {
            alarmManager.cancel(alarmIntent(slot));
            if (reminders && isActive(slot) && slotTime(slot) != null) {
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
        LOG.debug("Meal {} scheduled for {} (exact={})", slotName(slot), next.getTime(), exact);
    }

    private void onAlarm(final int slot) {
        if (slot < 0 || slot >= SLOTS) {
            return;
        }
        LOG.debug("Meal alarm for {}", slotName(slot));
        // schedule tomorrow before anything else
        scheduleAll();

        if (!isActive(slot) || !prefs().getBoolean(PREF_REMINDERS, true)) {
            return;
        }
        if (getMeal(slot) == null) {
            setMeal(slot, STATUS_PENDING, 0);
        }
        remind(slot, 0);
    }

    private void remind(final int slot, final int attempt) {
        final JSONObject meal = getMeal(slot);
        final String status = meal == null ? null : meal.optString("status");
        if (STATUS_EATEN.equals(status) || STATUS_SKIPPED.equals(status)) {
            return;
        }

        try {
            rpkService.launchApp(PACKAGE, "pages/index");
            sendJson(new JSONObject()
                    .put("type", "due")
                    .put("slot", slot)
                    .put("name", slotName(slot))
                    .put("time", formatTime(slotTime(slot)))
                    .put("planned", slotKcal(slot))
                    .put("foods", foodLabels(slot)));
        } catch (final JSONException e) {
            LOG.error("Failed to build meal reminder", e);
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
            switch (type) {
                case "sync":
                    break;
                case "free":
                    addFree(Math.min(MAX_FREE_KCAL, Math.max(0, json.optInt("kcal"))));
                    break;
                case "removeFree":
                    removeFree(json.optLong("id"));
                    break;
                case "eat":
                case "skip":
                case "undo":
                case "snooze":
                    final int slot = json.optInt("slot", -1);
                    if (slot < 0 || slot >= SLOTS) {
                        LOG.warn("Invalid diet message: {}", text);
                        return;
                    }
                    handler.removeCallbacksAndMessages(slotTokens[slot]);
                    if ("eat".equals(type)) {
                        setMeal(slot, STATUS_EATEN, Math.max(0, json.optInt("kcal", slotKcal(slot))));
                    } else if ("skip".equals(type)) {
                        setMeal(slot, STATUS_SKIPPED, 0);
                    } else if ("undo".equals(type)) {
                        clearMeal(slot);
                    } else {
                        handler.postAtTime(() -> remind(slot, 0), slotTokens[slot],
                                android.os.SystemClock.uptimeMillis() + SNOOZE_MS);
                    }
                    break;
                default:
                    LOG.warn("Unknown diet message: {}", text);
                    return;
            }
            sendToday();
        } catch (final JSONException e) {
            LOG.warn("Invalid diet message: {}", text, e);
        }
    }

    private void sendToday() {
        try {
            final JSONObject day = history.optJSONObject(today());
            final JSONObject meals = day == null ? null : day.optJSONObject("meals");
            final JSONArray mealList = new JSONArray();
            int eaten = 0;
            for (final int slot : orderedSlots()) {
                final JSONObject entry = meals == null ? null : meals.optJSONObject(String.valueOf(slot));
                final String status = entry == null ? "" : entry.optString("status");
                final int kcal = entry == null ? 0 : entry.optInt("kcal");
                if (STATUS_EATEN.equals(status)) {
                    eaten += kcal;
                }
                mealList.put(new JSONObject()
                        .put("slot", slot)
                        .put("name", slotName(slot))
                        .put("time", formatTime(slotTime(slot)))
                        .put("planned", slotKcal(slot))
                        .put("foods", foodLabels(slot))
                        .put("status", status)
                        .put("kcal", kcal)
                        .put("at", entry == null ? "" : entry.optString("at")));
            }

            final JSONArray freeList = new JSONArray();
            final JSONArray free = day == null ? null : day.optJSONArray("free");
            for (int i = 0; free != null && i < free.length(); i++) {
                final JSONObject entry = free.getJSONObject(i);
                eaten += entry.optInt("kcal");
                freeList.put(entry);
            }

            sendJson(new JSONObject()
                    .put("type", "today")
                    .put("goal", goal())
                    .put("eaten", eaten)
                    .put("meals", mealList)
                    .put("free", freeList));
        } catch (final JSONException e) {
            LOG.error("Failed to build diet state", e);
        }
    }

    /** Active meal slots sorted by time; meals without a time keep their slot order at the end. */
    private List<Integer> orderedSlots() {
        final List<Integer> slots = new ArrayList<>();
        for (int slot = 0; slot < SLOTS; slot++) {
            if (isActive(slot)) {
                slots.add(slot);
            }
        }
        Collections.sort(slots, (a, b) -> {
            final int[] ta = slotTime(a);
            final int[] tb = slotTime(b);
            final int ma = ta == null ? Integer.MAX_VALUE : ta[0] * 60 + ta[1];
            final int mb = tb == null ? Integer.MAX_VALUE : tb[0] * 60 + tb[1];
            return ma != mb ? Integer.compare(ma, mb) : Integer.compare(a, b);
        });
        return slots;
    }

    private void sendJson(final JSONObject json) {
        rpkService.sendAppMessage(PACKAGE, json.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
    }

    private static String now() {
        return new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date());
    }

    /** Today's record, created on first use with the current goal. */
    private JSONObject todayRecord() throws JSONException {
        JSONObject day = history.optJSONObject(today());
        if (day == null) {
            day = new JSONObject().put("meals", new JSONObject()).put("free", new JSONArray());
            history.put(today(), day);
        }
        // the goal of a day is the one in effect when it was last touched
        day.put("goal", goal());
        return day;
    }

    private JSONObject getMeal(final int slot) {
        final JSONObject day = history.optJSONObject(today());
        final JSONObject meals = day == null ? null : day.optJSONObject("meals");
        return meals == null ? null : meals.optJSONObject(String.valueOf(slot));
    }

    private void setMeal(final int slot, final String status, final int kcal) {
        try {
            todayRecord().getJSONObject("meals").put(String.valueOf(slot), new JSONObject()
                    .put("name", slotName(slot))
                    .put("time", formatTime(slotTime(slot)))
                    .put("planned", slotKcal(slot))
                    .put("foods", slotFoods(slot))
                    .put("status", status)
                    .put("kcal", kcal)
                    .put("at", now()));
            save();
        } catch (final JSONException e) {
            LOG.error("Failed to update meal", e);
        }
    }

    private void clearMeal(final int slot) {
        try {
            todayRecord().getJSONObject("meals").remove(String.valueOf(slot));
            save();
        } catch (final JSONException e) {
            LOG.error("Failed to clear meal", e);
        }
    }

    private void addFree(final int kcal) {
        if (kcal <= 0) {
            return;
        }
        try {
            todayRecord().getJSONArray("free").put(new JSONObject()
                    .put("id", System.currentTimeMillis())
                    .put("kcal", kcal)
                    .put("at", now()));
            save();
        } catch (final JSONException e) {
            LOG.error("Failed to add free calories", e);
        }
    }

    private void removeFree(final long id) {
        try {
            final JSONArray free = todayRecord().getJSONArray("free");
            for (int i = 0; i < free.length(); i++) {
                if (free.getJSONObject(i).optLong("id") == id) {
                    free.remove(i);
                    break;
                }
            }
            save();
        } catch (final JSONException e) {
            LOG.error("Failed to remove free calories", e);
        }
    }

    private void save() {
        final Calendar cutoff = Calendar.getInstance();
        cutoff.add(Calendar.DAY_OF_MONTH, -HISTORY_DAYS);
        final String cutoffDate = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(cutoff.getTime());
        final Iterator<String> keys = history.keys();
        while (keys.hasNext()) {
            if (keys.next().compareTo(cutoffDate) < 0) {
                keys.remove();
            }
        }
        try {
            Files.write(historyFile(getContext()).toPath(), history.toString().getBytes(StandardCharsets.UTF_8));
        } catch (final IOException e) {
            LOG.error("Failed to save diet history", e);
        }
    }

    private static File historyFile(final Context context) {
        return new File(context.getFilesDir(), HISTORY_FILE);
    }

    private static JSONObject loadHistory(final Context context) {
        final File file = historyFile(context);
        if (file.exists()) {
            try {
                return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            } catch (final JSONException | IOException e) {
                LOG.error("Failed to load diet history", e);
            }
        }
        return new JSONObject();
    }

    /** Writes the diet history as two CSV files (one line per day, one per entry) into the given directory. */
    public static List<File> exportCsv(final Context context, final File dir) throws IOException, JSONException {
        final JSONObject saved = loadHistory(context);
        final List<String> dates = new ArrayList<>();
        final Iterator<String> keys = saved.keys();
        while (keys.hasNext()) {
            dates.add(keys.next());
        }
        Collections.sort(dates);
        dir.mkdirs();

        final StringBuilder days = new StringBuilder("data;meta_kcal;consumido_kcal;refeicoes_kcal;livres_kcal;saldo_kcal;refeicoes_feitas;refeicoes_puladas\n");
        final StringBuilder entries = new StringBuilder("data;hora;tipo;refeicao;horario_previsto;previsto_kcal;kcal;alimentos\n");
        for (final String date : dates) {
            final JSONObject day = saved.getJSONObject(date);
            final int goal = day.optInt("goal");
            int mealKcal = 0;
            int freeKcal = 0;
            int eatenCount = 0;
            int skippedCount = 0;

            final JSONObject meals = day.optJSONObject("meals");
            final List<String> slots = new ArrayList<>();
            final Iterator<String> slotKeys = meals == null ? Collections.emptyIterator() : meals.keys();
            while (slotKeys.hasNext()) {
                slots.add(slotKeys.next());
            }
            Collections.sort(slots);
            for (final String slot : slots) {
                final JSONObject meal = meals.getJSONObject(slot);
                final String status = meal.optString("status");
                final String kind;
                if (STATUS_EATEN.equals(status)) {
                    kind = "refeicao";
                    mealKcal += meal.optInt("kcal");
                    eatenCount++;
                } else if (STATUS_SKIPPED.equals(status)) {
                    kind = "pulada";
                    skippedCount++;
                } else {
                    // reminded but never answered
                    kind = "sem_resposta";
                }
                entries.append(date).append(';')
                        .append(meal.optString("at")).append(';')
                        .append(kind).append(';')
                        .append(csv(meal.optString("name"))).append(';')
                        .append(meal.optString("time")).append(';')
                        .append(meal.optInt("planned")).append(';')
                        .append(meal.optInt("kcal")).append(';')
                        .append(csv(describeFoods(meal.optJSONArray("foods")))).append('\n');
            }

            final JSONArray free = day.optJSONArray("free");
            for (int i = 0; free != null && i < free.length(); i++) {
                final JSONObject entry = free.getJSONObject(i);
                freeKcal += entry.optInt("kcal");
                entries.append(date).append(';')
                        .append(entry.optString("at")).append(';')
                        .append("livre;;;0;")
                        .append(entry.optInt("kcal")).append(";\n");
            }

            final int total = mealKcal + freeKcal;
            days.append(date).append(';')
                    .append(goal).append(';')
                    .append(total).append(';')
                    .append(mealKcal).append(';')
                    .append(freeKcal).append(';')
                    .append(goal - total).append(';')
                    .append(eatenCount).append(';')
                    .append(skippedCount).append('\n');
        }

        final File daysFile = new File(dir, "dieta_dias.csv");
        final File entriesFile = new File(dir, "dieta_registros.csv");
        Files.write(daysFile.toPath(), days.toString().getBytes(StandardCharsets.UTF_8));
        Files.write(entriesFile.toPath(), entries.toString().getBytes(StandardCharsets.UTF_8));
        final List<File> files = new ArrayList<>();
        files.add(daysFile);
        files.add(entriesFile);
        return files;
    }

    /** "Arroz 150 g, Frango 120 g" */
    private static String describeFoods(final JSONArray foods) {
        final List<String> parts = new ArrayList<>();
        for (int i = 0; foods != null && i < foods.length(); i++) {
            final JSONObject food = foods.optJSONObject(i);
            final int grams = food.optInt("grams");
            parts.add(food.optString("name") + (grams > 0 ? " " + grams + " g" : ""));
        }
        return String.join(", ", parts);
    }

    private static String csv(final String value) {
        return value.replace(';', ',').replace('\n', ' ');
    }
}
