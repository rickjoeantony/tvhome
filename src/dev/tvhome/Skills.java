package dev.tvhome;

import android.content.Context;
import android.content.res.Resources;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * The assistant's knowledge of this TV, kept apart from AgentLoop so the always-on part of the
 * prompt stays small and the rest can be loaded only when a request needs it.
 */
final class Skills {

    private static String core;

    private Skills() {
    }

    /** The skill text that goes into every system prompt; "" when the build has none. */
    static synchronized String promptSection(Context c) {
        if (core == null) {
            core = readRaw(c, "tv_skill");
        }
        return core;
    }

    /** res/raw/name read as UTF-8, looked up by name so TV Home builds without it. */
    static String readRaw(Context c, String name) {
        int id = c.getResources().getIdentifier(name, "raw", c.getPackageName());
        if (id == 0) {
            return "";
        }
        try (InputStream in = c.getResources().openRawResource(id)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
            return out.toString("UTF-8").trim();
        } catch (IOException | Resources.NotFoundException e) {
            return "";
        }
    }
}
