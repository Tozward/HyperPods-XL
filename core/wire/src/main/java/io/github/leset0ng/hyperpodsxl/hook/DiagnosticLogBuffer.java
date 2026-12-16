package io.github.leset0ng.hyperpodsxl.hook;

import java.util.ArrayDeque;

/** Whole records, bounded by UTF-8 bytes and count, independently in each process. */
public final class DiagnosticLogBuffer {
    private final int maxBytes;
    private final int maxRecords;
    private final ArrayDeque<Entry> records = new ArrayDeque<>();
    private int bytes;

    private static final class Entry {
        final String text;
        final int bytes;

        Entry(String text, int bytes) {
            this.text = text;
            this.bytes = bytes;
        }
    }

    public DiagnosticLogBuffer(int maxBytes, int maxRecords) {
        if (maxBytes < 2 || maxRecords < 1) throw new IllegalArgumentException("Invalid log capacity");
        this.maxBytes = maxBytes;
        this.maxRecords = maxRecords;
    }

    public synchronized String add(String record) {
        return add(record, false);
    }

    /**
     * [alreadyClean] skips the redaction/limit pass for callers that produced the record with
     * {@link LogRedactor} themselves, so each log line is scrubbed once.
     */
    public synchronized String add(String record, boolean alreadyClean) {
        int limit = Math.min(8192, maxBytes - 1);
        String clean = alreadyClean
            ? (utf8Length(record) > limit ? LogRedactor.limitUtf8(record, limit) : record)
            : LogRedactor.limitUtf8(LogRedactor.redact(record), limit);
        int size = utf8Length(clean) + 1;
        while (!records.isEmpty() && (bytes + size > maxBytes || records.size() >= maxRecords)) {
            bytes -= records.removeFirst().bytes;
        }
        String stored = clean + "\n";
        records.addLast(new Entry(stored, size));
        bytes += size;
        return stored;
    }

    private static int utf8Length(String s) {
        int count = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char ch = s.charAt(i);
            if (ch < 0x80) {
                count += 1;
            } else if (ch < 0x800) {
                count += 2;
            } else if (Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                count += 4;
                i++;
            } else {
                count += 3;
            }
        }
        return count;
    }

    public synchronized String snapshot() {
        StringBuilder out = new StringBuilder(Math.max(0, bytes));
        for (Entry entry : records) out.append(entry.text);
        return out.toString();
    }
}
