package com.jaewon.foldersync.sync;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v2.1.3: device-common identity for SAF receipt tags.
 *
 * Up to 2.1.2 a receipt tag was keyed by the source file's SAF
 * document id. That id is assigned by the local documents provider,
 * NOT by Drive: the same Drive file carries a different docId on
 * every phone (verified on the real tag files — foldersync_v2.1.2.apk
 * was tagged doc=encoded=Cfhslp… by one phone and doc=encoded=J_2Fuz5…
 * by the other). readTags only counted tags whose #docid header
 * matched the reader's own docId, so every pass on every phone saw
 * exactly one tag — its own — and cleanup stuck at "수신 1/2"
 * forever. That is a different defect from the 2.1.2 shared-file
 * race: even with per-device tag files, a docId key can never match
 * across devices.
 *
 * The key is therefore built only from facts every device observes
 * identically for the same Drive file: its name, its size, and the
 * MD5 of its bytes (each device computes the MD5 over its own
 * verified download). A changed file gets a new MD5, hence a new
 * key, so tags for an old version can never release a new one —
 * the old md5sAgree rule is subsumed by the key, and kept as a
 * second check on the tag lines themselves.
 *
 * This class is deliberately free of Android imports so the key,
 * naming, build/parse and matching logic can be exercised on a
 * plain JVM (two simulated devices with different docIds).
 */
final class TagKeys {

    private TagKeys() {}

    // ---------- key ----------

    /**
     * Filename-safe base for one file version, identical on every
     * device. The MD5 and size come FIRST so the truncation below
     * can only ever shorten the (already sanitized) name part, never
     * the identity itself; the full name is also stored in the tag
     * header and verified on read, so a sanitized/truncated-name
     * collision can never merge two files' tag sets.
     */
    static String keyBase(String name, long size, String md5) {
        String id = (md5 == null || md5.isEmpty()) ? "nomd5" : md5;
        String prefix = id + "-" + size + "-";
        String safe = sanitize(name == null ? "" : name);
        String base = prefix + safe;
        if (base.length() > 100) {
            int keep = 100 - prefix.length() - 9;
            if (keep < 0) keep = 0;
            base = prefix + safe.substring(0, Math.min(keep, safe.length()))
                    + "-" + Integer.toHexString(
                            (name + "|" + size + "|" + id).hashCode());
        }
        return base;
    }

    /** This device's tag file for one key: `<keyBase>__<deviceId>.txt`. */
    static String tagFileName(String keyBase, String deviceId) {
        return keyBase + "__" + deviceId + ".txt";
    }

    /** Filename-level membership: any device's tag file for this key. */
    static boolean isTagFileFor(String fileName, String keyBase) {
        return fileName.startsWith(keyBase + "__")
                && fileName.endsWith(".txt");
    }

    /**
     * v2.2.9: the device that OWNS a tag file, taken from its name
     * (`<keyBase>__<deviceId>.txt`), or null when the name is not a
     * tag file for this key. Counting binds credit to this owner:
     * a tag file may only ever vouch for the device whose name it
     * carries, never for device lines somebody wrote into its body.
     */
    static String ownerOf(String fileName, String keyBase) {
        if (!isTagFileFor(fileName, keyBase)) return null;
        String owner = fileName.substring(keyBase.length() + 2,
                fileName.length() - ".txt".length());
        return owner.isEmpty() ? null : owner;
    }

    private static String sanitize(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean safe = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '.' || ch == '-' || ch == '_';
            sb.append(safe ? ch : '_');
        }
        return sb.toString();
    }

    // ---------- tag content ----------

    /**
     * One device's tag file body. The header repeats the full key
     * facts (name untruncated) so a reader can verify membership
     * from content, not from the filename alone.
     */
    static String buildContent(String name, long size, String md5,
                               String deviceId) {
        StringBuilder sb = new StringBuilder();
        sb.append("#filekey v1\n");
        sb.append("#name ").append(name == null ? "" : name).append('\n');
        sb.append("#size ").append(size).append('\n');
        sb.append("#md5 ").append(md5 == null ? "" : md5).append('\n');
        sb.append(deviceId);
        if (md5 != null && !md5.isEmpty()) sb.append(' ').append(md5);
        sb.append('\n');
        return sb.toString();
    }

    /** Parsed tag file: new (#filekey) format or legacy (#docid) one. */
    static final class Parsed {
        boolean newFormat;
        boolean legacy;
        String docId;                 // legacy header only
        String name;                  // new-format header
        long size = Long.MIN_VALUE;   // new-format header
        String md5;                   // new-format header
        final Map<String, String> devices = new LinkedHashMap<>();
    }

    static Parsed parse(String text) {
        Parsed p = new Parsed();
        boolean sawFilekey = false;
        boolean sawDocid = false;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("#filekey")) { sawFilekey = true; continue; }
            if (t.startsWith("#docid")) {
                sawDocid = true;
                p.docId = t.substring("#docid".length()).trim();
                continue;
            }
            if (t.startsWith("#name ")) {
                p.name = t.substring("#name ".length());
                continue;
            }
            if (t.startsWith("#size ")) {
                try {
                    p.size = Long.parseLong(
                            t.substring("#size ".length()).trim());
                } catch (NumberFormatException ignored) {
                    // A corrupt size header simply never matches.
                }
                continue;
            }
            if (t.startsWith("#md5 ")) {
                p.md5 = t.substring("#md5 ".length()).trim();
                continue;
            }
            if (t.startsWith("#")) continue; // unknown header, ignore
            String[] parts = t.split("\\s+");
            p.devices.put(parts[0], parts.length > 1 ? parts[1] : "");
        }
        p.newFormat = sawFilekey;
        p.legacy = sawDocid && !sawFilekey;
        return p;
    }

    /**
     * True only when the tag's header names exactly this file
     * version (name + size + MD5). Legacy tags never match: they
     * carry no filename, so counting them could credit a different
     * file that happens to share bytes (v2.1.3 ignores them; they
     * are swept as orphans when the original is cleaned up).
     */
    static boolean matchesFile(Parsed p, String name, long size,
                               String md5) {
        if (p == null || !p.newFormat) return false;
        if (p.name == null || !p.name.equals(name)) return false;
        if (p.size != size) return false;
        String pm = p.md5 == null ? "" : p.md5;
        String m = md5 == null ? "" : md5;
        return pm.equals(m);
    }

    /**
     * True when a legacy tag's device lines carry at least one MD5
     * and every MD5 present equals the given one — the orphan-sweep
     * test for tags written under another device's docId, whose
     * filenames cannot be recognised from here.
     */
    static boolean allDeviceMd5sEqual(Parsed p, String md5) {
        if (p == null || md5 == null || md5.isEmpty()) return false;
        boolean any = false;
        for (String v : p.devices.values()) {
            if (v == null || v.isEmpty()) continue;
            if (!v.equals(md5)) return false;
            any = true;
        }
        return any;
    }
}
