/*  Copyright (C) 2023-2024 José Rebelo

    This file is part of Gadgetbridge.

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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.Location;
import android.location.LocationManager;

import androidx.core.content.ContextCompat;

import com.google.protobuf.ByteString;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventAppInfo;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventNotificationControl;
import nodomain.freeyourgadget.gadgetbridge.devices.xiaomi.XiaomiFWHelper;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceApp;
import nodomain.freeyourgadget.gadgetbridge.model.NotificationSpec;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.Rpk;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.RpkAppStatus;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.RpkLaunch;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.RpkInfo;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.RpkInfoList;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.RpkList;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.RpkMessage;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.XiaomiProto;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.XiaomiSupport;
import nodomain.freeyourgadget.gadgetbridge.util.GB;
import nodomain.freeyourgadget.gadgetbridge.util.StringUtils;

public class XiaomiRpkService extends AbstractXiaomiService implements XiaomiDataUploadService.Callback {
    private static final Logger LOG = LoggerFactory.getLogger(XiaomiRpkService.class);

    public static final int COMMAND_TYPE = 20;

    public static final int CMD_RPK_LIST = 0;
    public static final int CMD_RPK_SET = 1;
    public static final int CMD_RPK_DELETE = 3;
    public static final int CMD_RPK_INSTALL = 1;
    public static final int CMD_RPK_INSTALLED = 2;
    public static final int CMD_APP_LAUNCH = 4;
    public static final int CMD_APP_STATUS_REQUEST = 6;
    public static final int CMD_APP_STATUS = 7;
    public static final int CMD_APP_MESSAGE_SEND = 8;
    public static final int CMD_APP_MESSAGE_RECEIVED = 9;

    public static final int APP_STATUS_CONNECTED = 1;

    // Interconnect bridge between watch quick apps and phone apps
    public static final String ACTION_APP_MESSAGE_RECEIVED = "nodomain.freeyourgadget.gadgetbridge.xiaomi.APP_MESSAGE_RECEIVED";
    public static final String ACTION_SEND_APP_MESSAGE = "nodomain.freeyourgadget.gadgetbridge.xiaomi.SEND_APP_MESSAGE";
    public static final String EXTRA_PACKAGE = "package";
    public static final String EXTRA_TEXT = "text";

    // ZapReply quick app: lists recent replyable chats and replies through the notification's reply action
    public static final String ZAPREPLY_PACKAGE = "com.nsalgado.zapreply";
    private static final int ZAPREPLY_MAX_CHATS = 8;
    private static final int ZAPREPLY_MAX_TEXT = 120;
    private static final int ZAPREPLY_MAX_HISTORY = 10;
    private static final String ZAPREPLY_FILE = "zapreply_chats.json";
    // SHA-1 of the certificate ZapReply is signed with, used before the app has talked to us
    private static final ByteString ZAPREPLY_FINGERPRINT = ByteString.copyFrom(GB.hexStringToByteArray("0b82938b9c7ddeb2758323ca30f11a8f678095c5"));
    private static final List<String> ZAPREPLY_APPS = Arrays.asList("com.whatsapp", "com.whatsapp.w4b");


    // Not null if we're installing a firmware
    private XiaomiFWHelper fwHelper = null;

    private final XiaomiMedsBridge medsBridge;
    private final XiaomiTreinoBridge treinoBridge;
    private final XiaomiDietaBridge dietaBridge;

    public XiaomiRpkService(final XiaomiSupport support) {
        super(support);
        medsBridge = new XiaomiMedsBridge(support, this);
        treinoBridge = new XiaomiTreinoBridge(support, this);
        dietaBridge = new XiaomiDietaBridge(support, this);
    }

    private final List<GBDeviceApp> apps = new ArrayList<>();
    private final Map<String, ByteString> shaMap = new HashMap<>();
    // Signature fingerprints the watch announced for each quick app, needed to address messages
    private final Map<String, ByteString> appFingerprints = new HashMap<>();

    // Most recent replyable chats, keyed by app and sender, newest last
    private final LinkedHashMap<String, ZapChat> zapChats = new LinkedHashMap<>();
    private int nextZapChatId = 1;
    private boolean zapChatsLoaded = false;

    private static class ZapChat {
        String key;
        int id;
        long replyHandle;
        String name;
        String app;
        int unread;
        final List<ZapMessage> history = new ArrayList<>();

        void add(final String text, final boolean me, final long time) {
            history.add(new ZapMessage(text, me, time));
            while (history.size() > ZAPREPLY_MAX_HISTORY) {
                history.remove(0);
            }
        }

        ZapMessage last() {
            return history.isEmpty() ? null : history.get(history.size() - 1);
        }
    }

    private static class ZapMessage {
        final String text;
        final boolean me;
        final long time;

        ZapMessage(final String text, final boolean me, final long time) {
            this.text = text;
            this.me = me;
            this.time = time;
        }
    }

    private final BroadcastReceiver sendAppMessageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(final Context context, final Intent intent) {
            final String packageName = intent.getStringExtra(EXTRA_PACKAGE);
            final String text = intent.getStringExtra(EXTRA_TEXT);
            if (packageName != null && intent.hasExtra("launch")) {
                launchApp(packageName, intent.getStringExtra("launch"));
                return;
            }
            if (packageName == null || text == null) {
                LOG.warn("Missing package or text in send app message intent");
                return;
            }
            sendAppMessage(packageName, text.getBytes(StandardCharsets.UTF_8));
        }
    };

    @Override
    public void initialize() {
        if (!zapChatsLoaded) {
            loadZapChats();
            zapChatsLoaded = true;
        }

        // initialize runs on every reconnect
        unregisterSendAppMessageReceiver();
        ContextCompat.registerReceiver(
                getSupport().getContext(),
                sendAppMessageReceiver,
                new IntentFilter(ACTION_SEND_APP_MESSAGE),
                ContextCompat.RECEIVER_EXPORTED
        );
        medsBridge.initialize();
        treinoBridge.initialize();
        dietaBridge.initialize();
    }

    @Override
    public void dispose() {
        unregisterSendAppMessageReceiver();
        medsBridge.dispose();
        treinoBridge.dispose();
        dietaBridge.dispose();
    }

    private void unregisterSendAppMessageReceiver() {
        try {
            getSupport().getContext().unregisterReceiver(sendAppMessageReceiver);
        } catch (final IllegalArgumentException ignored) {
            // not registered
        }
    }

    @Override
    public void handleCommand(final XiaomiProto.Command cmd) {
        switch (cmd.getSubtype()) {
            case CMD_RPK_LIST:
                handleRpkList(cmd.getRpk().getRpkList());
                return;
            case CMD_RPK_INSTALLED:
                LOG.debug("Got rpk install complete notification");
                requestRpkList();
                return;
            case CMD_RPK_DELETE:
                // Band may send a delete response in some cases
                LOG.debug("Got rpk delete response");
                requestRpkList();
                return;
            case CMD_APP_STATUS_REQUEST:
                handleAppStatusRequest(cmd.getRpk().getRpkDel());
                return;
            case CMD_APP_MESSAGE_RECEIVED:
                handleAppMessage(cmd.getRpk().getRpkMessage());
                return;
            case CMD_RPK_INSTALL:
                final int installStatus = cmd.getRpk().getRpkInstallStart().getCmd();
                LOG.debug("Got rpk install response, status={}", installStatus);
                if (installStatus != 0) {
                    LOG.warn("Rpk install rejected with status {} for {}", installStatus, fwHelper != null ? fwHelper.getId() : "null");
                    return;
                }
                LOG.debug("Rpk install accepted, starting upload");
                setDeviceBusy();
                getSupport().getDataUploadService().setCallback(this);
                getSupport().getDataUploadService().requestUpload(XiaomiDataUploadService.TYPE_RPK, fwHelper.getBytes());
                return;
        }

        LOG.warn("Unknown rpk command {}: {}", cmd.getSubtype(), cmd);
    }

    private void handleAppStatusRequest(final RpkInfoList app) {
        LOG.debug("Watch app {} requested phone app status, fingerprint {}", app.getId(), GB.hexdump(app.getSha().toByteArray()));
        appFingerprints.put(app.getId(), app.getSha());

        // Gadgetbridge acts as the phone counterpart, so always report it as connected
        getSupport().sendCommand("send app status " + app.getId(),
                XiaomiProto.Command.newBuilder()
                        .setType(COMMAND_TYPE)
                        .setSubtype(CMD_APP_STATUS)
                        .setRpk(Rpk.newBuilder()
                                .setRpkAppStatus(RpkAppStatus.newBuilder()
                                        .setApp(app)
                                        .setStatus(APP_STATUS_CONNECTED)
                                )
                        )
                        .build());
    }

    private void handleAppMessage(final RpkMessage message) {
        final String packageName = message.getApp().getId();
        final String text = message.getContent().toString(StandardCharsets.UTF_8);
        LOG.debug("Got message from watch app {}: {}", packageName, text);
        appFingerprints.put(packageName, message.getApp().getSha());

        if (ZAPREPLY_PACKAGE.equals(packageName)) {
            handleZapReplyMessage(text);
            return;
        }
        if (XiaomiMedsBridge.PACKAGE.equals(packageName)) {
            medsBridge.handleMessage(text);
            return;
        }
        if (XiaomiTreinoBridge.PACKAGE.equals(packageName)) {
            treinoBridge.handleMessage(text);
            return;
        }
        if (XiaomiDietaBridge.PACKAGE.equals(packageName)) {
            dietaBridge.handleMessage(text);
            return;
        }

        final Intent intent = new Intent(ACTION_APP_MESSAGE_RECEIVED);
        intent.putExtra(EXTRA_PACKAGE, packageName);
        intent.putExtra(EXTRA_TEXT, text);
        getSupport().getContext().sendBroadcast(intent);
    }

    public void onNotification(final NotificationSpec notificationSpec) {
        if (!ZAPREPLY_APPS.contains(notificationSpec.getSourceAppId())) {
            return;
        }
        if (notificationSpec.isGroupConversation()) {
            // ZapReply only handles personal chats
            return;
        }
        if (notificationSpec.getAttachedActions() == null) {
            return;
        }

        Long replyHandle = null;
        for (final NotificationSpec.Action action : notificationSpec.getAttachedActions()) {
            if (action != null && action.isReply()) {
                replyHandle = action.getHandle();
                break;
            }
        }
        if (replyHandle == null) {
            return;
        }

        final String name = StringUtils.getFirstOf(notificationSpec.getSender(), notificationSpec.getTitle());
        final String key = notificationSpec.getSourceAppId() + "|" + name;

        ZapChat chat = zapChats.remove(key);
        if (chat == null) {
            chat = new ZapChat();
            chat.key = key;
            chat.id = nextZapChatId++;
            chat.name = name;
            chat.app = StringUtils.ensureNotNull(notificationSpec.getSourceName());
        }
        chat.replyHandle = replyHandle;

        // Messaging apps re-post the same notification on updates, so skip repeated text
        final String text = StringUtils.truncate(StringUtils.ensureNotNull(notificationSpec.getBody()), ZAPREPLY_MAX_TEXT);
        final ZapMessage last = chat.last();
        final boolean isNew = !text.isEmpty() && (last == null || last.me || !last.text.equals(text));
        if (isNew) {
            chat.add(text, false, notificationSpec.getWhen());
            chat.unread++;
        }

        // Re-insert so the chat moves to the end (newest)
        zapChats.put(key, chat);
        while (zapChats.size() > ZAPREPLY_MAX_CHATS) {
            final Iterator<String> it = zapChats.keySet().iterator();
            it.next();
            it.remove();
        }

        saveZapChats();

        if (isNew) {
            // Bring ZapReply up on the watch, it requests the chats once it connects
            launchApp(ZAPREPLY_PACKAGE, "pages/index");
        }
        if (appFingerprints.containsKey(ZAPREPLY_PACKAGE)) {
            sendZapChats();
        }
    }

    public void launchApp(final String packageName, final String uri) {
        ByteString fingerprint = appFingerprints.get(packageName);
        // our own quick apps share the same signing certificate
        if (fingerprint == null && (ZAPREPLY_PACKAGE.equals(packageName) || XiaomiMedsBridge.PACKAGE.equals(packageName) || XiaomiTreinoBridge.PACKAGE.equals(packageName) || XiaomiDietaBridge.PACKAGE.equals(packageName))) {
            fingerprint = ZAPREPLY_FINGERPRINT;
        }

        LOG.debug("Launching watch app {} at {}", packageName, uri);
        final RpkInfoList.Builder app = RpkInfoList.newBuilder().setId(packageName);
        if (fingerprint != null) {
            app.setSha(fingerprint);
        }
        getSupport().sendCommand("launch app " + packageName,
                XiaomiProto.Command.newBuilder()
                        .setType(COMMAND_TYPE)
                        .setSubtype(CMD_APP_LAUNCH)
                        .setRpk(Rpk.newBuilder()
                                .setRpkLaunch(RpkLaunch.newBuilder()
                                        .setApp(app)
                                        .setUri(uri)
                                )
                        )
                        .build());
    }

    private void handleZapReplyMessage(final String text) {
        try {
            final JSONObject json = new JSONObject(text);
            switch (json.optString("type")) {
                case "sync":
                    sendZapReplies();
                    sendZapChats();
                    return;
                case "reply":
                    handleZapReply(json.getInt("id"), json.getString("text"));
                    return;
                case "location":
                    handleZapLocation(json.getInt("id"));
                    return;
                case "history":
                    sendZapHistory(json.getInt("id"));
                    return;
                case "clear":
                    LOG.debug("Clearing {} ZapReply chats", zapChats.size());
                    zapChats.clear();
                    saveZapChats();
                    sendZapChats();
                    return;
            }
            LOG.warn("Unknown ZapReply message: {}", text);
        } catch (final JSONException e) {
            LOG.warn("Invalid ZapReply message: {}", text, e);
        }
    }

    private void handleZapReply(final int id, final String reply) throws JSONException {
        ZapChat target = null;
        for (final ZapChat chat : zapChats.values()) {
            if (chat.id == id) {
                target = chat;
                break;
            }
        }

        if (target == null || target.replyHandle == 0) {
            // chats restored from disk have no reply action until a new message arrives
            LOG.warn("ZapReply chat {} not found or not replyable", id);
            target = null;
        } else {
            LOG.debug("Replying to {} via notification {}: {}", target.name, id, reply);
            final GBDeviceEventNotificationControl event = new GBDeviceEventNotificationControl();
            event.handle = target.replyHandle;
            event.reply = reply;
            event.event = GBDeviceEventNotificationControl.Event.REPLY;
            getSupport().evaluateGBDeviceEvent(event);
            target.add(StringUtils.truncate(reply, ZAPREPLY_MAX_TEXT), true, System.currentTimeMillis());
            target.unread = 0;
            saveZapChats();
        }

        final JSONObject ack = new JSONObject()
                .put("type", "sent")
                .put("id", id)
                .put("ok", target != null);
        sendZapMessage(ack);
    }

    private void sendZapChats() {
        try {
            final JSONArray chats = new JSONArray();
            // Newest first
            final List<ZapChat> ordered = new ArrayList<>(zapChats.values());
            Collections.reverse(ordered);
            // unread chats first, keeping recency order within each group (stable sort)
            Collections.sort(ordered, (a, b) -> Boolean.compare(b.unread > 0, a.unread > 0));
            for (final ZapChat chat : ordered) {
                final ZapMessage last = chat.last();
                final String preview = last == null ? "" : (last.me ? "Você: " : "") + last.text;
                chats.put(new JSONObject()
                        .put("id", chat.id)
                        .put("name", chat.name)
                        .put("text", preview)
                        .put("app", chat.app)
                        .put("ts", last == null ? 0 : last.time)
                        .put("unread", chat.unread));
            }
            final JSONObject json = new JSONObject()
                    .put("type", "chats")
                    .put("chats", chats);
            sendZapMessage(json);
        } catch (final JSONException e) {
            LOG.error("Failed to build ZapReply chats", e);
        }
    }

    private void handleZapLocation(final int id) throws JSONException {
        final Location location = getLastKnownLocation();
        if (location == null) {
            LOG.warn("No location available for ZapReply");
            sendZapMessage(new JSONObject().put("type", "sent").put("id", id).put("ok", false));
            return;
        }
        final String link = String.format(Locale.ROOT, "https://maps.google.com/?q=%.6f,%.6f", location.getLatitude(), location.getLongitude());
        handleZapReply(id, "Tô aqui: " + link);
    }

    // Most recent fix from any provider; avoids waiting for a new GPS fix
    private Location getLastKnownLocation() {
        final LocationManager locationManager = (LocationManager) getSupport().getContext().getSystemService(Context.LOCATION_SERVICE);
        Location best = null;
        try {
            for (final String provider : locationManager.getProviders(true)) {
                final Location location = locationManager.getLastKnownLocation(provider);
                if (location != null && (best == null || location.getTime() > best.getTime())) {
                    best = location;
                }
            }
        } catch (final SecurityException e) {
            LOG.warn("No location permission", e);
        }
        return best;
    }

    private File zapChatsFile() {
        return new File(getSupport().getContext().getFilesDir(), ZAPREPLY_FILE);
    }

    // Only the text history is persisted, reply actions do not survive a restart
    private void saveZapChats() {
        try {
            final JSONArray chats = new JSONArray();
            for (final ZapChat chat : zapChats.values()) {
                final JSONArray history = new JSONArray();
                for (final ZapMessage message : chat.history) {
                    history.put(new JSONObject().put("t", message.text).put("me", message.me).put("ts", message.time));
                }
                chats.put(new JSONObject()
                        .put("key", chat.key)
                        .put("id", chat.id)
                        .put("name", chat.name)
                        .put("app", chat.app)
                        .put("unread", chat.unread)
                        .put("history", history));
            }
            final JSONObject json = new JSONObject()
                    .put("nextId", nextZapChatId)
                    .put("chats", chats);
            Files.write(zapChatsFile().toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
        } catch (final JSONException | IOException e) {
            LOG.error("Failed to save ZapReply chats", e);
        }
    }

    private void loadZapChats() {
        final File file = zapChatsFile();
        if (!file.exists()) {
            return;
        }
        try {
            final JSONObject json = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            nextZapChatId = json.optInt("nextId", 1);
            final JSONArray chats = json.getJSONArray("chats");
            for (int i = 0; i < chats.length(); i++) {
                final JSONObject c = chats.getJSONObject(i);
                final ZapChat chat = new ZapChat();
                chat.key = c.getString("key");
                chat.id = c.getInt("id");
                chat.name = c.getString("name");
                chat.app = c.optString("app");
                chat.unread = c.optInt("unread", 0);
                final JSONArray history = c.getJSONArray("history");
                for (int j = 0; j < history.length(); j++) {
                    final JSONObject m = history.getJSONObject(j);
                    chat.add(m.getString("t"), m.getBoolean("me"), m.optLong("ts", 0));
                }
                zapChats.put(chat.key, chat);
            }
            LOG.debug("Loaded {} ZapReply chats", zapChats.size());
        } catch (final JSONException | IOException e) {
            LOG.error("Failed to load ZapReply chats", e);
        }
    }

    public void sendZapReplies() {
        final JSONArray replies = new JSONArray();
        for (int i = 1; i <= 16; i++) {
            final String reply = getDevicePrefs().getString("canned_reply_" + i, null);
            if (!StringUtils.isNullOrEmpty(reply)) {
                replies.put(reply);
            }
        }
        if (replies.length() == 0) {
            // keep the defaults built into the watch app
            return;
        }

        try {
            final JSONObject json = new JSONObject()
                    .put("type", "replies")
                    .put("replies", replies);
            sendZapMessage(json);
        } catch (final JSONException e) {
            LOG.error("Failed to build ZapReply replies", e);
        }
    }

    private void sendZapHistory(final int id) throws JSONException {
        ZapChat target = null;
        for (final ZapChat chat : zapChats.values()) {
            if (chat.id == id) {
                target = chat;
                break;
            }
        }
        if (target == null) {
            LOG.warn("ZapReply chat {} not found for history", id);
            return;
        }

        // opening a chat on the watch marks it as read
        if (target.unread > 0) {
            target.unread = 0;
            saveZapChats();
        }

        final JSONArray messages = new JSONArray();
        for (final ZapMessage message : target.history) {
            messages.put(new JSONObject()
                    .put("t", message.text)
                    .put("me", message.me)
                    .put("ts", message.time));
        }
        final JSONObject json = new JSONObject()
                .put("type", "history")
                .put("id", id)
                .put("messages", messages);
        sendZapMessage(json);
    }

    // The watch font has no glyphs outside the BMP (most emoji), and rendering them crashed the band
    private static String stripUnsupportedChars(final String text) {
        final StringBuilder sb = new StringBuilder(text.length());
        text.codePoints()
                .filter(cp -> cp <= 0xFFFF && cp != 0xFE0F && cp != 0x200D)
                .forEach(sb::appendCodePoint);
        return sb.toString().replaceAll("\\s{2,}", " ").trim();
    }

    private void sendZapMessage(final JSONObject json) {
        sendAppMessage(ZAPREPLY_PACKAGE, stripUnsupportedChars(json.toString()).getBytes(StandardCharsets.UTF_8));
    }

    public void sendAppMessage(final String packageName, final byte[] content) {
        final ByteString fingerprint = appFingerprints.get(packageName);
        if (fingerprint == null) {
            LOG.warn("Unknown fingerprint for watch app {}, open it on the watch first", packageName);
        }

        LOG.debug("Sending message to watch app {}", packageName);
        final RpkInfoList.Builder app = RpkInfoList.newBuilder().setId(packageName);
        if (fingerprint != null) {
            app.setSha(fingerprint);
        }
        getSupport().sendCommand("send app message " + packageName,
                XiaomiProto.Command.newBuilder()
                        .setType(COMMAND_TYPE)
                        .setSubtype(CMD_APP_MESSAGE_SEND)
                        .setRpk(Rpk.newBuilder()
                                .setRpkMessage(RpkMessage.newBuilder()
                                        .setApp(app)
                                        .setContent(ByteString.copyFrom(content))
                                )
                        )
                        .build());
    }

    public void requestRpkList() {
        getSupport().sendCommand("request rpk list", COMMAND_TYPE, CMD_RPK_LIST);
    }

    public void deleteRpk(UUID uuid) {
        for (GBDeviceApp app : apps) {
            if (app.getUUID().equals(uuid)) {
                String packageName = app.getCreator();
                ByteString sha = shaMap.get(packageName);
                LOG.debug("Deleting rpk: id={}", packageName);
                getSupport().sendCommand("delete rpk",
                        XiaomiProto.Command.newBuilder()
                                .setType(COMMAND_TYPE)
                                .setSubtype(CMD_RPK_DELETE)
                                .setRpk(Rpk.newBuilder()
                                        .setRpkDel(
                                                RpkInfoList.newBuilder()
                                                        .setId(packageName)
                                                        .setSha(sha)
                                        )
                                )
                                .build());
                // Band sends no response to delete — request list immediately after
                requestRpkList();
                return;
            }
        }
        LOG.warn("Unknown rpk uuid {}", uuid);
    }

    public void installRpk(final XiaomiFWHelper fwHelper) {
        assert fwHelper.isValid();
        assert fwHelper.isRpk();

        this.fwHelper = fwHelper;

        LOG.debug("Sending install request for rpk: id={}, versionCode={}, size={}", fwHelper.getId(), fwHelper.getVersionCode(), fwHelper.getBytes().length);
        getSupport().sendCommand("install rpk " + fwHelper.getId(),
                XiaomiProto.Command.newBuilder()
                        .setType(COMMAND_TYPE)
                        .setSubtype(CMD_RPK_INSTALL)
                        .setRpk(Rpk.newBuilder()
                                .setRpkInfo(
                                        RpkInfo.newBuilder()
                                                .setId(fwHelper.getId())
                                                .setUnknown2(fwHelper.getVersionCode())
                                                .setSize(fwHelper.getBytes().length)
                                ))
                        .build());
    }

    private void handleRpkList(final RpkList rpkList) {
        LOG.debug("Got {} rpks", rpkList.getRpkInfoCount());
        apps.clear();
        shaMap.clear();
        for (var info : rpkList.getRpkInfoList()) {
            shaMap.put(info.getId(), info.getSha());
            String packageName = info.getId();
            String appName = info.getName();

            GBDeviceApp gbDeviceApp = new GBDeviceApp(UUID.nameUUIDFromBytes(packageName.getBytes()), appName, packageName, "", GBDeviceApp.Type.APP_GENERIC);
            apps.add(gbDeviceApp);
        }
        final List<GBDeviceApp> appsAndFaces = new ArrayList<>(apps);
        appsAndFaces.addAll(getSupport().getWatchfaceService().getInstalledFacesCache());
        final GBDeviceEventAppInfo appInfoCmd = new GBDeviceEventAppInfo();
        appInfoCmd.apps = appsAndFaces.toArray(new GBDeviceApp[0]);
        getSupport().evaluateGBDeviceEvent(appInfoCmd);
    }


    @Override
    public void onUploadFinish(final boolean success) {
        final int notificationMessage = success ? R.string.uploadrpkoperation_complete : R.string.uploadrpkoperation_failed;

        onUploadProgress(notificationMessage, 100, false);

        if (getSupport().getConnectionSpecificSupport() != null) {
            getSupport().getConnectionSpecificSupport().runOnQueue("rpk upload finish", () -> {
                LOG.debug("Rpk upload finished: {}", success);
                getSupport().getDataUploadService().setCallback(null);
                unsetDeviceBusy();

                // List refresh is triggered by CMD_RPK_INSTALLED notification from the band

                fwHelper = null;
            });
        }
    }

    @Override
    public void onUploadProgress(final int progressPercent) {
        onUploadProgress(R.string.uploadwatchfaceoperation_in_progress, progressPercent, true);
    }

    private void onUploadProgress(final int stringResource, final int progressPercent, final boolean ongoing) {
        if (getSupport().getConnectionSpecificSupport() != null)
            getSupport().getConnectionSpecificSupport().onUploadProgress(stringResource, progressPercent, ongoing);
    }

    private void setDeviceBusy() {
        final GBDevice device = getSupport().getDevice();
        device.setBusyTask(R.string.uploading_rpk, getSupport().getContext());
        device.sendDeviceUpdateIntent(getSupport().getContext());
    }

    private void unsetDeviceBusy() {
        final GBDevice device = getSupport().getDevice();
        if (device != null && device.isConnected()) {
            if (device.isBusy()) {
                device.unsetBusyTask();
                device.sendDeviceUpdateIntent(getSupport().getContext());
            }
            device.sendDeviceUpdateIntent(getSupport().getContext());
        }
    }

    public Collection<? extends GBDeviceApp> getInstalledAppsCache() {
        return Collections.unmodifiableList(apps);
    }
}
