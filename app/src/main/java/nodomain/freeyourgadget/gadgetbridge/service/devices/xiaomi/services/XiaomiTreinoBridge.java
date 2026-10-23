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

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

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
import java.util.Date;
import java.util.List;
import java.util.Locale;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.XiaomiSupport;

/**
 * Workout log for the "Treino" quick app. The phone keeps the session and the rest timer, so the
 * watch app can be closed between sets: when the rest is over the app is opened again on the watch.
 */
public class XiaomiTreinoBridge {
    private static final Logger LOG = LoggerFactory.getLogger(XiaomiTreinoBridge.class);

    public static final String PACKAGE = "com.nsalgado.treino";

    public static final String[] FICHA_IDS = {"1", "2", "3", "4", "5", "6", "7"};
    public static final String PREF_REST = "treino_rest";
    public static final String PREF_FICHA_NAME_PREFIX = "treino_name_";
    public static final String PREF_FICHA_PREFIX = "treino_ficha_";
    public static final String DEFAULT_REST = "90";


    private final XiaomiSupport support;
    private final XiaomiRpkService rpkService;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Object restToken = new Object();

    private JSONObject state = new JSONObject();
    private boolean loaded = false;

    // The exercise's load setting is the only load: edits on the phone go to the watch right away
    private final SharedPreferences.OnSharedPreferenceChangeListener prefsListener = (prefs, key) -> {
        if (key != null && key.startsWith("treino_") && key.endsWith("_load")) {
            sendState(false);
        }
    };

    private static class Exercise {
        final String prefix;
        final String name;
        final int sets;
        final int reps;
        final double load;

        Exercise(final String prefix, final String name, final int sets, final int reps, final double load) {
            this.prefix = prefix;
            this.name = name;
            this.sets = sets;
            this.reps = reps;
            this.load = load;
        }
    }

    public XiaomiTreinoBridge(final XiaomiSupport support, final XiaomiRpkService rpkService) {
        this.support = support;
        this.rpkService = rpkService;
    }

    public void initialize() {
        if (!loaded) {
            loadState();
            prefs().registerOnSharedPreferenceChangeListener(prefsListener);
            loaded = true;
        }
        // a rest that was running when we lost the connection is rescheduled
        final JSONObject session = state.optJSONObject("session");
        if (session != null && session.optLong("restUntil", 0) > System.currentTimeMillis()) {
            scheduleRestEnd(session.optLong("restUntil") - System.currentTimeMillis());
        }
    }

    public void dispose() {
        handler.removeCallbacksAndMessages(null);
        if (loaded) {
            prefs().unregisterOnSharedPreferenceChangeListener(prefsListener);
            loaded = false;
        }
    }

    private SharedPreferences prefs() {
        return GBApplication.getDeviceSpecificSharedPrefs(support.getDevice().getAddress());
    }

    private String fichaName(final String id) {
        final String name = prefs().getString(PREF_FICHA_NAME_PREFIX + id, "").trim();
        if (!name.isEmpty()) {
            return name;
        }
        // unnamed workouts are numbered by their position in the list, like in the hub
        final int position = activeFichas().indexOf(id) + 1;
        return "Treino " + (position > 0 ? position : id);
    }

    /** Workouts the user kept in the list (added/removed in the My apps hub). */
    private List<String> activeFichas() {
        final List<String> ids = new ArrayList<>();
        for (final String id : prefs().getString("treino_slots", "1,2,3").split(",")) {
            if (!id.trim().isEmpty()) {
                ids.add(id.trim());
            }
        }
        return ids;
    }

    private List<Exercise> fichaExercises(final String id) {
        final List<Exercise> exercises = new ArrayList<>();
        for (final String slot : prefs().getString("treino_" + id + "_exslots", "").split(",")) {
            if (slot.trim().isEmpty()) {
                continue;
            }
            final String prefix = "treino_" + id + "_ex_" + slot.trim() + "_";
            final String name = prefs().getString(prefix + "name", "").trim();
            if (name.isEmpty()) {
                continue;
            }
            exercises.add(new Exercise(
                    prefix,
                    name,
                    parsePositive(prefs().getString(prefix + "sets", "3"), 3),
                    parsePositive(prefs().getString(prefix + "reps", "10"), 10),
                    parseLoad(prefs().getString(prefix + "load", "0"))
            ));
        }
        return exercises;
    }

    private static double parseLoad(final String value) {
        try {
            return Math.max(0, Double.parseDouble(value.trim().replace(',', '.')));
        } catch (final NumberFormatException e) {
            return 0;
        }
    }

    private static int parsePositive(final String value, final int fallback) {
        try {
            final int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }

    private long restMillis() {
        try {
            return Math.max(10, Integer.parseInt(prefs().getString(PREF_REST, DEFAULT_REST).trim())) * 1000L;
        } catch (final NumberFormatException e) {
            return Integer.parseInt(DEFAULT_REST) * 1000L;
        }
    }

    public void handleMessage(final String text) {
        try {
            final JSONObject json = new JSONObject(text);
            switch (json.optString("type")) {
                case "sync":
                    break;
                case "start":
                    startSession(json.getString("ficha"));
                    break;
                case "done":
                    completeSet(json.optDouble("load", 0), json.optInt("reps", 0));
                    break;
                case "setLoad":
                    // changed on the watch: store it as the exercise's load, so the phone shows it
                    setCurrentLoad(json.optDouble("load", 0));
                    return;
                case "skipRest":
                    endRest(false);
                    break;
                case "skipExercise":
                    moveToNextPending(true);
                    break;
                case "goto":
                    gotoExercise(json.optInt("ex", 0));
                    break;
                case "finish":
                    finishSession();
                    break;
                case "dismissSummary":
                    state.remove("summary");
                    saveState();
                    break;
                default:
                    LOG.warn("Unknown workout message: {}", text);
                    return;
            }
            sendState(false);
        } catch (final JSONException e) {
            LOG.warn("Invalid workout message: {}", text, e);
        }
    }

    private void startSession(final String ficha) throws JSONException {
        if (fichaExercises(ficha).isEmpty()) {
            return;
        }
        handler.removeCallbacksAndMessages(restToken);
        state.remove("summary");
        state.put("session", new JSONObject()
                .put("ficha", ficha)
                .put("started", System.currentTimeMillis())
                .put("ex", 0)
                .put("set", 1)
                .put("restUntil", 0)
                // sets done per exercise index
                .put("doneSets", new JSONObject())
                .put("volume", 0));
        saveState();
    }

    private static int doneSets(final JSONObject session, final int ex) {
        final JSONObject done = session.optJSONObject("doneSets");
        return done == null ? 0 : done.optInt(String.valueOf(ex), 0);
    }

    private void completeSet(final double load, final int reps) throws JSONException {
        final JSONObject session = state.optJSONObject("session");
        if (session == null) {
            return;
        }
        final List<Exercise> exercises = fichaExercises(session.getString("ficha"));
        final int ex = session.getInt("ex");
        if (ex >= exercises.size()) {
            finishSession();
            return;
        }
        final Exercise exercise = exercises.get(ex);
        final int set = session.getInt("set");

        JSONObject last = state.optJSONObject("last");
        if (last == null) {
            last = new JSONObject();
            state.put("last", last);
        }
        last.put(exercise.name, new JSONObject().put("load", load).put("reps", reps));
        prefs().edit().putString(exercise.prefix + "load", formatLoad(load)).apply();

        JSONArray log = state.optJSONArray("log");
        if (log == null) {
            log = new JSONArray();
            state.put("log", log);
        }
        log.put(new JSONObject()
                .put("session", session.optLong("started"))
                .put("workout", fichaName(session.getString("ficha")))
                .put("date", new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date()))
                .put("exercise", exercise.name)
                .put("set", set)
                .put("load", load)
                .put("reps", reps));

        JSONObject done = session.optJSONObject("doneSets");
        if (done == null) {
            done = new JSONObject();
            session.put("doneSets", done);
        }
        done.put(String.valueOf(ex), Math.max(doneSets(session, ex), set));
        session.put("volume", session.optDouble("volume", 0) + load * reps);

        if (doneSets(session, ex) < exercise.sets) {
            session.put("set", doneSets(session, ex) + 1);
        } else if (!moveToNextPending(false)) {
            // every set of every exercise is done
            finishSession();
            return;
        }

        final long rest = restMillis();
        session.put("restUntil", System.currentTimeMillis() + rest);
        scheduleRestEnd(rest);
        saveState();
    }

    /**
     * Goes to the next exercise that still has sets to do, after the current one and wrapping
     * around. Returns false if there is none left.
     */
    private boolean moveToNextPending(final boolean clearRest) throws JSONException {
        final JSONObject session = state.optJSONObject("session");
        if (session == null) {
            return false;
        }
        final List<Exercise> exercises = fichaExercises(session.getString("ficha"));
        final int current = session.getInt("ex");
        for (int step = 1; step <= exercises.size(); step++) {
            final int candidate = (current + step) % exercises.size();
            if (doneSets(session, candidate) < exercises.get(candidate).sets) {
                session.put("ex", candidate);
                session.put("set", doneSets(session, candidate) + 1);
                if (clearRest) {
                    handler.removeCallbacksAndMessages(restToken);
                    session.put("restUntil", 0);
                }
                saveState();
                return true;
            }
        }
        if (clearRest) {
            finishSession();
        }
        return false;
    }

    private void gotoExercise(final int ex) throws JSONException {
        final JSONObject session = state.optJSONObject("session");
        if (session == null) {
            return;
        }
        final List<Exercise> exercises = fichaExercises(session.getString("ficha"));
        if (ex < 0 || ex >= exercises.size()) {
            return;
        }
        handler.removeCallbacksAndMessages(restToken);
        session.put("ex", ex);
        session.put("set", Math.min(doneSets(session, ex) + 1, exercises.get(ex).sets));
        session.put("restUntil", 0);
        saveState();
    }

    private static String formatLoad(final double load) {
        return load == Math.floor(load) ? String.valueOf((long) load) : String.valueOf(load);
    }

    private void setCurrentLoad(final double load) throws JSONException {
        final Exercise exercise = currentExercise();
        if (exercise != null) {
            // the listener above sends the new state back to the watch
            prefs().edit().putString(exercise.prefix + "load", formatLoad(load)).apply();
        }
    }

    private Exercise currentExercise() throws JSONException {
        final JSONObject session = state.optJSONObject("session");
        if (session == null) {
            return null;
        }
        final List<Exercise> exercises = fichaExercises(session.getString("ficha"));
        final int ex = session.getInt("ex");
        return ex < exercises.size() ? exercises.get(ex) : null;
    }

    /** Ends the workout, keeping a session record (date, workout, duration, sets, volume) if anything was done. */
    private void finishSession() {
        handler.removeCallbacksAndMessages(restToken);
        final JSONObject session = state.optJSONObject("session");
        state.remove("session");
        if (session != null) {
            try {
                int sets = 0;
                final JSONObject done = session.optJSONObject("doneSets");
                if (done != null) {
                    final java.util.Iterator<String> keys = done.keys();
                    while (keys.hasNext()) {
                        sets += done.optInt(keys.next(), 0);
                    }
                }
                if (sets > 0) {
                    final long started = session.optLong("started", System.currentTimeMillis());
                    final long minutes = Math.max(1, (System.currentTimeMillis() - started) / 60000);
                    final int exercisesDone = done == null ? 0 : done.length();
                    final JSONObject record = new JSONObject()
                            .put("id", started)
                            .put("date", new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(started)))
                            .put("workout", fichaName(session.getString("ficha")))
                            .put("minutes", minutes)
                            .put("sets", sets)
                            .put("exercises", exercisesDone)
                            .put("volume", Math.round(session.optDouble("volume", 0)));
                    JSONArray sessions = state.optJSONArray("sessions");
                    if (sessions == null) {
                        sessions = new JSONArray();
                        state.put("sessions", sessions);
                    }
                    sessions.put(record);
                    // shown once on the watch as the "workout done" screen
                    state.put("summary", record);
                }
            } catch (final JSONException e) {
                LOG.error("Failed to record workout session", e);
            }
        }
        saveState();
    }

    private void scheduleRestEnd(final long delayMs) {
        handler.removeCallbacksAndMessages(restToken);
        handler.postAtTime(() -> endRest(true), restToken, SystemClock.uptimeMillis() + delayMs);
    }

    private void endRest(final boolean openApp) {
        handler.removeCallbacksAndMessages(restToken);
        final JSONObject session = state.optJSONObject("session");
        if (session == null) {
            return;
        }
        try {
            session.put("restUntil", 0);
        } catch (final JSONException e) {
            LOG.error("Failed to end rest", e);
        }
        saveState();
        if (openApp) {
            LOG.debug("Rest over, opening the workout app");
            rpkService.launchApp(PACKAGE, "pages/index");
            sendState(true);
        }
    }

    private void sendState(final boolean restOver) {
        try {
            final JSONArray fichas = new JSONArray();
            for (final String id : activeFichas()) {
                final int count = fichaExercises(id).size();
                if (count > 0) {
                    fichas.put(new JSONObject().put("id", id).put("name", fichaName(id)).put("count", count));
                }
            }

            final JSONArray sessions = state.optJSONArray("sessions");
            final JSONObject json = new JSONObject()
                    .put("type", "state")
                    .put("restOver", restOver)
                    .put("fichas", fichas)
                    .put("totalWorkouts", sessions == null ? 0 : sessions.length());

            final JSONObject summary = state.optJSONObject("summary");
            if (summary != null) {
                json.put("summary", summary);
            }

            final JSONObject session = state.optJSONObject("session");
            if (session != null) {
                final String ficha = session.getString("ficha");
                final List<Exercise> exercises = fichaExercises(ficha);
                final int ex = Math.min(session.getInt("ex"), Math.max(0, exercises.size() - 1));
                if (!exercises.isEmpty()) {
                    final Exercise exercise = exercises.get(ex);
                    final JSONObject last = state.optJSONObject("last");
                    final JSONObject lastEntry = last == null ? null : last.optJSONObject(exercise.name);
                    final long restLeft = Math.max(0, session.optLong("restUntil", 0) - System.currentTimeMillis());

                    int totalSets = 0;
                    int doneTotal = 0;
                    final JSONArray list = new JSONArray();
                    for (int i = 0; i < exercises.size(); i++) {
                        final Exercise e = exercises.get(i);
                        final int doneHere = Math.min(doneSets(session, i), e.sets);
                        totalSets += e.sets;
                        doneTotal += doneHere;
                        list.put(new JSONObject()
                                .put("i", i)
                                .put("name", e.name)
                                .put("done", doneHere)
                                .put("sets", e.sets));
                    }

                    json.put("session", new JSONObject()
                            .put("fichaName", fichaName(ficha))
                            .put("ex", ex + 1)
                            .put("exCount", exercises.size())
                            .put("name", exercise.name)
                            .put("set", session.getInt("set"))
                            .put("sets", exercise.sets)
                            .put("reps", exercise.reps)
                            .put("lastLoad", exercise.load)
                            .put("lastReps", lastEntry == null ? exercise.reps : lastEntry.optInt("reps", exercise.reps))
                            .put("restLeft", restLeft / 1000)
                            .put("restTotal", restMillis() / 1000)
                            .put("doneSets", doneTotal)
                            .put("totalSets", totalSets)
                            .put("exercises", list));
                }
            }
            rpkService.sendAppMessage(PACKAGE, json.toString().getBytes(StandardCharsets.UTF_8));
        } catch (final JSONException e) {
            LOG.error("Failed to build workout state", e);
        }
    }

    /** Writes the workout history as two CSV files (sessions and sets) into the given directory. */
    public static List<File> exportCsv(final android.content.Context context, final File dir) throws IOException, JSONException {
        final File stateFile = new File(context.getFilesDir(), "treino_state.json");
        final JSONObject saved = stateFile.exists()
                ? new JSONObject(new String(Files.readAllBytes(stateFile.toPath()), StandardCharsets.UTF_8))
                : new JSONObject();
        dir.mkdirs();

        final StringBuilder sessions = new StringBuilder("data;treino;minutos;series;exercicios;volume_kg\n");
        final JSONArray sessionList = saved.optJSONArray("sessions");
        for (int i = 0; sessionList != null && i < sessionList.length(); i++) {
            final JSONObject r = sessionList.getJSONObject(i);
            sessions.append(r.optString("date")).append(';')
                    .append(csv(r.optString("workout"))).append(';')
                    .append(r.optLong("minutes")).append(';')
                    .append(r.optInt("sets")).append(';')
                    .append(r.optInt("exercises")).append(';')
                    .append(r.optLong("volume")).append('\n');
        }

        final StringBuilder sets = new StringBuilder("data;treino;exercicio;serie;carga_kg;repeticoes\n");
        final JSONArray log = saved.optJSONArray("log");
        for (int i = 0; log != null && i < log.length(); i++) {
            final JSONObject r = log.getJSONObject(i);
            sets.append(r.optString("date")).append(';')
                    .append(csv(r.optString("workout"))).append(';')
                    .append(csv(r.optString("exercise"))).append(';')
                    .append(r.optInt("set")).append(';')
                    .append(formatLoad(r.optDouble("load", 0)).replace('.', ',')).append(';')
                    .append(r.optInt("reps")).append('\n');
        }

        final File sessionsFile = new File(dir, "treino_sessoes.csv");
        final File setsFile = new File(dir, "treino_series.csv");
        Files.write(sessionsFile.toPath(), sessions.toString().getBytes(StandardCharsets.UTF_8));
        Files.write(setsFile.toPath(), sets.toString().getBytes(StandardCharsets.UTF_8));
        final List<File> files = new ArrayList<>();
        files.add(sessionsFile);
        files.add(setsFile);
        return files;
    }

    private static String csv(final String value) {
        return value.replace(';', ',').replace('\n', ' ');
    }

    private File stateFile() {
        return new File(support.getContext().getFilesDir(), "treino_state.json");
    }

    private void loadState() {
        final File file = stateFile();
        if (!file.exists()) {
            return;
        }
        try {
            state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (final JSONException | IOException e) {
            LOG.error("Failed to load workout state", e);
        }
    }

    private void saveState() {
        try {
            Files.write(stateFile().toPath(), state.toString().getBytes(StandardCharsets.UTF_8));
        } catch (final IOException e) {
            LOG.error("Failed to save workout state", e);
        }
    }
}
