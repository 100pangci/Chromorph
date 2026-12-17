// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
package org.cem.loader.host;

import org.cem.loader.ipc.Json;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** One authenticated world, one bounded transfer. Only complete files reach V8. */
final class ContentScriptBundle {
    private static final int PART = 60 * 1024;
    private static final int MAX_BYTES = 1024 * 1024;

    interface Reader {
        Map<String, Object> next(int offset) throws Exception;
    }

    private static int number(Object field) throws IOException {
        if (field instanceof Long || field instanceof Integer) {
            long value = ((Number) field).longValue();
            if (value >= 0 && value <= 2 * MAX_BYTES) return (int) value;
        }
        throw new IOException("invalid script transfer size");
    }

    static List<?> read(Map<String, Object> packet, Reader reader) throws Exception {
        Object files = packet.get("scripts");
        if (packet.containsKey("scriptPart")) {
            int total = number(packet.get("scriptBytes"));
            if (total == 0) throw new IOException("empty script transfer");
            ByteBuffer data = ByteBuffer.allocate(total);
            while (true) {
                Object part = packet.get("scriptPart");
                if (!(part instanceof String) || ((String) part).length() > PART / 3 * 4
                        || number(packet.get("scriptOffset")) != data.position()
                        || number(packet.get("scriptBytes")) != total
                        || packet.containsKey("scripts") || packet.containsKey("events")
                        || packet.containsKey("pending")) {
                    throw new IOException("inconsistent script transfer");
                }
                byte[] bytes = Base64.getDecoder().decode((String) part);
                if (bytes.length != Math.min(PART, data.remaining())) {
                    throw new IOException("unexpected script part length");
                }
                data.put(bytes);
                if (!data.hasRemaining()) break;
                packet = reader.next(data.position());
            }
            data.flip();
            files = Json.parseArray(StandardCharsets.UTF_8.newDecoder().decode(data).toString());
        } else if (packet.containsKey("scriptBytes") || packet.containsKey("scriptOffset")) {
            throw new IOException("missing script part");
        }
        if (!(files instanceof List)) throw new IOException("expected script list");
        List<?> scripts = (List<?>) files;
        if (scripts.isEmpty() || scripts.size() > 32) throw new IOException("invalid file count");
        int remaining = MAX_BYTES;
        for (Object file : scripts) {
            if (!(file instanceof String)) throw new IOException("invalid script");
            remaining -= ((String) file).getBytes(StandardCharsets.UTF_8).length;
            if (remaining < 0) throw new IOException("script budget exceeded");
        }
        return scripts;
    }
}
