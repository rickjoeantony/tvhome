package dev.tvhome;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sets up IPTV sources from a computer, so playlist URLs, passwords and MAC addresses needn't be
 * typed with the remote. Only callers holding DUMP (adb shell) can reach it; tools/iptv-config.sh
 * sends, for example:
 *
 *   am broadcast -n dev.tvhome/.IptvConfigReceiver --es op add --es type_b64 bTN1
 *       --es name_b64 ... --es url_b64 ...
 *
 * op is add (a new source from the field extras, then loads its channels), update (id and the
 * fields to change), remove (id), refresh (id, or every enabled source), list or uas (the
 * User-Agent templates). A field is a string extra named as in FIELDS, or FIELD_b64 holding UTF-8
 * in base64, which survives both shells; id may be a source's name too. Answers with what
 * happened. Passwords never appear in the answer and MACs only by their last digits.
 */
public final class IptvConfigReceiver extends BroadcastReceiver {

    /** The fields a source has, as the script's set subcommand and Settings name them. */
    static final String[] FIELDS = {"type", "name", "url", "username", "password", "mac", "serial", "device_id",
            "device_id2", "signature", "ua", "user_agent", "referer", "origin", "headers", "epg_url", "player",
            "enabled", "live_only", "derive_ids", "adult"};
    static final String[] PLAYERS = {IptvSource.PLAYER_AUTO, IptvSource.PLAYER_BUILTIN, IptvSource.PLAYER_VLC,
            IptvSource.PLAYER_KODI};

    @Override
    public void onReceive(Context context, Intent intent) {
        String op = value(intent, "op");
        setResultData(run(context, op == null ? "list" : op, intent));
    }

    private static String run(Context c, String op, Intent intent) {
        switch (op) {
            case "add": {
                IptvSource source = new IptvSource();
                String type = value(intent, "type");
                String error = type == null ? "no type" : set(source, "type", type);
                if (error == null && IptvSource.STALKER.equals(source.type)) {
                    source.uaTemplate = "mag"; // what a portal expects unless told otherwise
                }
                if (error == null) {
                    error = apply(intent, source);
                }
                if (error == null) {
                    error = missing(source);
                }
                if (error != null) {
                    return "error: " + error;
                }
                IptvStore.save(c, source);
                IptvStore.refresh(c, source.id, null);
                return "added " + source.id + " (" + source.label() + "), loading its channels";
            }
            case "update": {
                IptvSource source = find(c, value(intent, "id"));
                if (source == null) {
                    return "error: no source " + value(intent, "id") + "; ls lists them";
                }
                String error = apply(intent, source);
                if (error != null) {
                    return "error: " + error + "; nothing changed";
                }
                IptvStore.save(c, source);
                return "updated " + source.id + "; refresh " + source.id + " loads the channels again\n"
                        + describe(c, source);
            }
            case "remove": {
                IptvSource source = find(c, value(intent, "id"));
                if (source == null) {
                    return "error: no source " + value(intent, "id");
                }
                IptvStore.remove(c, source.id);
                return "removed " + source.id + " (" + source.label() + ")";
            }
            case "refresh": {
                String id = value(intent, "id");
                IptvSource named = find(c, id);
                StringBuilder done = new StringBuilder("refreshing");
                for (IptvSource source : IptvStore.sources(c)) {
                    if (named != null ? named.id.equals(source.id) : id == null && source.enabled) {
                        IptvStore.refresh(c, source.id, null);
                        done.append(' ').append(source.id);
                    }
                }
                return done.toString().equals("refreshing") ? "error: no source " + id : done.toString();
            }
            case "list": {
                List<IptvSource> sources = IptvStore.sources(c);
                if (sources.isEmpty()) {
                    return "no IPTV sources; add one with add-m3u, add-xtream or add-stalker";
                }
                StringBuilder list = new StringBuilder();
                for (IptvSource source : sources) {
                    list.append(list.length() > 0 ? "\n" : "").append(describe(c, source));
                }
                return list.toString();
            }
            case "uas": {
                StringBuilder list = new StringBuilder();
                for (int i = 0; i < UserAgents.IDS.length; i++) {
                    String id = UserAgents.IDS[i];
                    list.append(i > 0 ? "\n" : "").append(id).append("  ").append(UserAgents.NAMES[i]).append("  ")
                            .append(UserAgents.CUSTOM.equals(id) ? "(your own: --ua-custom STRING)"
                                    : UserAgents.forTemplate(id, null));
                }
                return list.toString();
            }
            default:
                return "error: unknown op " + op + "; use add, update, remove, refresh, list or uas";
        }
    }

    /** Every field extra present, in FIELDS order; the first problem stops it. */
    private static String apply(Intent intent, IptvSource source) {
        for (String field : FIELDS) {
            String text = value(intent, field);
            if (text != null && !(field.equals("type") && text.equals(source.type))) {
                String error = set(source, field, text);
                if (error != null) {
                    return error;
                }
            }
        }
        return null;
    }

    /** What a new source still needs before it can load, or null. */
    static String missing(IptvSource source) {
        if (source.url.isEmpty()) {
            return IptvSource.M3U.equals(source.type) ? "no playlist URL"
                    : IptvSource.XTREAM.equals(source.type) ? "no server URL" : "no portal URL";
        }
        if (IptvSource.XTREAM.equals(source.type) && (source.username.isEmpty() || source.password.isEmpty())) {
            return "an Xtream Codes account needs a username and password";
        }
        if (IptvSource.STALKER.equals(source.type) && source.mac.isEmpty()) {
            return "a Stalker portal needs a MAC address";
        }
        return null;
    }

    /**
     * Sets one field from text; null when done, else what was wrong. URLs get http:// when they
     * have no scheme, MACs are written 00:1A:79:XX:XX:XX, headers are a JSON object or
     * "Name: value" lines, and a custom User-Agent string picks the Custom template.
     */
    static String set(IptvSource source, String field, String value) {
        String text = value.trim();
        switch (field) {
            case "type":
                if (!text.equals(IptvSource.M3U) && !text.equals(IptvSource.XTREAM) && !text.equals(IptvSource.STALKER)) {
                    return "type must be m3u, xtream or stalker";
                }
                source.type = text;
                return null;
            case "name":
                source.name = text;
                return null;
            case "url":
                source.url = withScheme(text);
                return null;
            case "username":
                source.username = text;
                return null;
            case "password":
                source.password = value; // spaces may be part of it
                return null;
            case "mac": {
                String mac = mac(text);
                if (mac == null) {
                    return "a MAC address is six pairs of hex digits, like 00:1A:79:12:34:56";
                }
                source.mac = mac;
                return null;
            }
            case "serial":
                source.serial = text;
                return null;
            case "device_id":
                source.deviceId = text;
                return null;
            case "device_id2":
                source.deviceId2 = text;
                return null;
            case "signature":
                source.signature = text;
                return null;
            case "ua":
                for (String id : UserAgents.IDS) {
                    if (id.equals(text)) {
                        source.uaTemplate = id;
                        return null;
                    }
                }
                return "no User-Agent template " + text + "; uas lists them";
            case "user_agent":
                source.userAgent = text;
                if (!text.isEmpty()) {
                    source.uaTemplate = UserAgents.CUSTOM;
                }
                return null;
            case "referer":
                source.referer = withScheme(text);
                return null;
            case "origin":
                source.origin = withScheme(text);
                return null;
            case "headers": {
                Map<String, String> headers = headers(value);
                if (headers == null) {
                    return "headers are a JSON object or Name: value lines";
                }
                source.extraHeaders = headers;
                return null;
            }
            case "epg_url":
                source.epgUrl = withScheme(text);
                return null;
            case "player":
                for (String player : PLAYERS) {
                    if (player.equals(text)) {
                        source.player = player;
                        return null;
                    }
                }
                return "player must be auto, builtin, vlc or kodi";
            case "enabled":
            case "live_only":
            case "derive_ids":
            case "adult": {
                Boolean on = bool(text);
                if (on == null) {
                    return field + " must be true or false";
                }
                if (field.equals("enabled")) {
                    source.enabled = on;
                } else if (field.equals("live_only")) {
                    source.liveOnly = on;
                } else if (field.equals("derive_ids")) {
                    source.deriveIds = on;
                } else {
                    source.adult = on;
                }
                return null;
            }
            default:
                return "no field " + field + "; fields: " + String.join(" ", FIELDS);
        }
    }

    /** 00:1A:79:XX:XX:XX from 12 hex digits with or without separators; "" stays ""; null if not a MAC. */
    static String mac(String text) {
        String hex = text.replaceAll("[:\\-. ]", "").toUpperCase(java.util.Locale.ROOT);
        if (hex.isEmpty()) {
            return "";
        }
        if (!hex.matches("[0-9A-F]{12}")) {
            return null;
        }
        return hex.replaceAll("(..)(?!$)", "$1:");
    }

    /** ••:AB:CD: enough to tell MACs apart, not enough to copy one off the screen. */
    static String maskedMac(String mac) {
        return mac.length() < 5 ? "••" : "••:" + mac.substring(mac.length() - 5);
    }

    /** The URL without its query, which often holds a login or token. */
    static String shownUrl(String url) {
        int query = url.indexOf('?');
        return query < 0 ? url : url.substring(0, query) + "?…";
    }

    private static String withScheme(String url) {
        return url.isEmpty() || url.matches("(?s)[a-zA-Z][a-zA-Z0-9+.-]*://.*") ? url : "http://" + url;
    }

    /** A JSON object or "Name: value" lines; empty text clears them; null if neither. */
    private static Map<String, String> headers(String text) {
        Map<String, String> headers = new LinkedHashMap<>();
        String trimmed = text.trim();
        if (trimmed.startsWith("{")) {
            try {
                JSONObject json = new JSONObject(trimmed);
                for (Iterator<String> names = json.keys(); names.hasNext(); ) {
                    String name = names.next();
                    headers.put(name, json.getString(name));
                }
                return headers;
            } catch (JSONException e) {
                return null;
            }
        }
        for (String line : trimmed.split("\\r?\\n")) {
            if (line.trim().isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                return null;
            }
            headers.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
        }
        return headers;
    }

    private static Boolean bool(String text) {
        switch (text.toLowerCase(java.util.Locale.ROOT)) {
            case "true": case "1": case "on": case "yes":
                return true;
            case "false": case "0": case "off": case "no":
                return false;
            default:
                return null;
        }
    }

    /** The source with this id, else the one with this name (any case), else null. */
    private static IptvSource find(Context c, String id) {
        if (id == null) {
            return null;
        }
        IptvSource byId = IptvStore.source(c, id);
        if (byId != null) {
            return byId;
        }
        for (IptvSource source : IptvStore.sources(c)) {
            if (source.label().equalsIgnoreCase(id)) {
                return source;
            }
        }
        return null;
    }

    /** Two lines: id, type, on or off, name and status; then its settings, secrets masked. */
    private static String describe(Context c, IptvSource source) {
        StringBuilder line = new StringBuilder(source.id).append("  ").append(source.type).append("  ")
                .append(source.enabled ? "on" : "off").append("  ").append(source.label()).append("  ")
                .append(IptvStore.status(c, source.id))
                .append("\n    url=").append(shownUrl(source.url));
        if (!source.username.isEmpty()) {
            line.append(" username=").append(source.username);
        }
        if (!source.password.isEmpty()) {
            line.append(" password=set");
        }
        if (!source.mac.isEmpty()) {
            line.append(" mac=").append(maskedMac(source.mac));
        }
        line.append(" ua=").append(source.uaTemplate);
        if (!source.referer.isEmpty()) {
            line.append(" referer=").append(source.referer);
        }
        if (!source.origin.isEmpty()) {
            line.append(" origin=").append(source.origin);
        }
        if (!source.extraHeaders.isEmpty()) {
            line.append(" headers=").append(String.join(",", source.extraHeaders.keySet()));
        }
        if (!source.epgUrl.isEmpty()) {
            line.append(" epg_url=").append(shownUrl(source.epgUrl));
        }
        return line.append(" player=").append(source.player).append(" live_only=").append(source.liveOnly).toString();
    }

    /** FIELD_b64 decoded, else the FIELD extra as text (or an --ez boolean), else null. */
    private static String value(Intent intent, String field) {
        Bundle extras = intent.getExtras();
        if (extras == null || !extras.containsKey(field) && !extras.containsKey(field + "_b64")) {
            return null;
        }
        String b64 = extras.getString(field + "_b64");
        if (b64 != null) {
            try {
                return new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        String plain = extras.getString(field);
        return plain != null ? plain : String.valueOf(extras.getBoolean(field));
    }
}
