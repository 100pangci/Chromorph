// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One command from the native scripting executor. No renderer-supplied targets. */
final class DocumentInjection {
    final String id, kind;
    final List<String> code = new ArrayList<>();
    final List<String> keys = new ArrayList<>();

    DocumentInjection(Map<?, ?> packet, String document) throws IOException {
        if (document == null || !document.matches("[A-Fa-f0-9]{32}")
                || !document.equalsIgnoreCase(text(packet.get("documentId")))) {
            throw new IOException("wrong document");
        }
        id = text(packet.get("id"));
        kind = text(packet.get("kind"));
        if (!id.matches("[A-Fa-f0-9]{32}") || !(packet.get("sources") instanceof List)) {
            throw new IOException("invalid command");
        }
        List<?> sources = (List<?>) packet.get("sources");
        if (sources.isEmpty() || sources.size() > 32) throw new IOException("invalid sources");
        for (Object source : sources) {
            switch (kind) {
                case "main":
                case "isolated":
                    code.add(text(source));
                    break;
                case "insert":
                case "remove":
                    if (!(source instanceof Map)) throw new IOException();
                    Map<?, ?> item = (Map<?, ?>) source;
                    String key = text(item.get("key"));
                    if (key.isEmpty()) throw new IOException();
                    keys.add(key);
                    if ("insert".equals(kind)) code.add(text(item.get("text")));
                    else if (item.containsKey("text")) throw new IOException();
                    break;
                default:
                    throw new IOException("unsupported injection");
            }
        }
    }

    private static String text(Object value) throws IOException {
        if (!(value instanceof String)) throw new IOException();
        return (String) value;
    }

    interface StyleHost {
        String create() throws IOException;
        void replace(String sheet, String text) throws IOException;
    }

    // Each instance belongs to a single extension and a single live document.
    // Only opaque native injection keys cross the IPC boundary. Blink removes
    // the last matching key, including when the same source was added twice.
    static final class Styles {
        private final List<String> keys = new ArrayList<>();
        private final List<String> sheets = new ArrayList<>();
        private final Set<String> allocated = new HashSet<>();

        void apply(DocumentInjection task, StyleHost host) throws IOException {
            if ("insert".equals(task.kind)) {
                if (allocated.size() + task.keys.size() > 64) throw new IOException("sheet budget");
                int start = sheets.size();
                try {
                    for (int i = 0; i < task.keys.size(); ++i) {
                        String sheet = host.create();
                        if (sheet == null || sheet.isEmpty() || !allocated.add(sheet)) {
                            throw new IOException("ambiguous sheet");
                        }
                        keys.add(task.keys.get(i));
                        sheets.add(sheet);
                        host.replace(sheet, task.code.get(i));
                    }
                } catch (IOException failure) {
                    try {
                        while (sheets.size() > start) erase(sheets.size() - 1, host);
                    } catch (IOException rollback) {
                        failure.addSuppressed(rollback);
                    }
                    throw failure;
                }
            } else if ("remove".equals(task.kind)) {
                for (String key : task.keys) {
                    int at = keys.lastIndexOf(key);
                    if (at >= 0) erase(at, host);
                }
            } else throw new IOException();
        }

        void clear(StyleHost host) throws IOException {
            while (!sheets.isEmpty()) erase(sheets.size() - 1, host);
        }

        private void erase(int at, StyleHost host) throws IOException {
            host.replace(sheets.get(at), "");
            sheets.remove(at);
            keys.remove(at);
        }
    }
}
