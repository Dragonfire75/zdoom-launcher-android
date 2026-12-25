package com.raylib.zdoom.launcher;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Android only extracts/loads plain "libname.so" files, but engines built on desktop-style CMake record
 * versioned names inside the ELF itself (DT_NEEDED "libzmusic.so.1", DT_SONAME "libzmusic.so.1").
 * Renaming the file to libzmusic.so is therefore not enough: dlopen still asks for "libzmusic.so.1".
 *
 * This rewrites those dynamic-string entries IN PLACE ("libzmusic.so.1" -> "libzmusic.so") by writing a single
 * NUL byte, so the names inside the ELF match the file names on disk. No patchelf needed, safe to run repeatedly.
 */
public final class ElfFix {
    private ElfFix() {}

    private static final String[] SYSTEM = {
        "libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libEGL.so", "libGLESv1_CM.so",
        "libGLESv2.so", "libGLESv3.so", "libOpenSLES.so", "libz.so", "libjnigraphics.so", "libstdc++.so",
        "libvulkan.so", "libmediandk.so", "libnativewindow.so", "libaaudio.so",
        // Termux clang links C++ code against libc++_shared.so; treat it as satisfiable so NEEDED
        // "libc++_shared.so" is NOT stripped to something wrong. If it is missing on disk the
        // loud System.load() in EngineHostActivity reports it instead of a silent black screen.
        "libc++_shared.so"
    };

    /** Strips ".1" style suffixes: "libfoo.so.1.2" -> "libfoo.so"; returns null when there is nothing to strip. */
static String stripVersion(String n) {
    if (n.startsWith("libc++_shared.so")) return null;   // C++ runtime: keep the exact SONAME
    int i = n.indexOf(".so.");
    if (i < 0) return null;
    String tail = n.substring(i + 4);
    if (tail.isEmpty() || !tail.matches("[0-9]+(\\.[0-9]+)*")) return null;
    return n.substring(0, i + 3);
}

    /** Renames libfoo.so.N -> libfoo.so in dir, then fixes the names stored inside every .so. Returns a log. */
    public static String fixDirectory(File dir) {
        StringBuilder log = new StringBuilder();
        File[] files = dir.listFiles();
        if (files == null) return "";
        for (File f : files) {
            String base = stripVersion(f.getName());
            if (base != null && f.isFile()) {
                File t = new File(dir, base);
                if (!t.exists() && f.renameTo(t)) log.append("renamed ").append(f.getName()).append(" -> ").append(base).append('\n');
            }
        }
        files = dir.listFiles();
        if (files == null) return log.toString();
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".so")) {
                try { fixFile(f, dir, log); }
                catch (Throwable t) { log.append("ElfFix ").append(f.getName()).append(": ").append(t).append('\n'); }
            }
        }
        return log.toString();
    }

    private static boolean isSystem(String n) {
        for (String s : SYSTEM) if (s.equals(n)) return true;
        return false;
    }

    private static void fixFile(File f, File dir, StringBuilder log) throws Exception {
        RandomAccessFile r = new RandomAccessFile(f, "rw");
        try {
            byte[] id = new byte[16];
            r.seek(0); r.readFully(id);
            if (id[0] != 0x7f || id[1] != 'E' || id[2] != 'L' || id[3] != 'F') return;
            boolean is64 = id[4] == 2;
            ByteOrder bo = id[5] == 2 ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN;

            byte[] hdr = new byte[64];
            r.seek(0); r.readFully(hdr);
            ByteBuffer h = ByteBuffer.wrap(hdr).order(bo);
            long phoff = is64 ? h.getLong(32) : (h.getInt(28) & 0xffffffffL);
            int phentsize = h.getShort(is64 ? 54 : 42) & 0xffff;
            int phnum = h.getShort(is64 ? 56 : 44) & 0xffff;

            List<long[]> loads = new ArrayList<>();      // {vaddr, offset, filesz}
            long dynOff = -1, dynSize = 0;
            byte[] ph = new byte[phentsize];
            for (int i = 0; i < phnum; i++) {
                r.seek(phoff + (long) i * phentsize); r.readFully(ph);
                ByteBuffer p = ByteBuffer.wrap(ph).order(bo);
                int type = p.getInt(0);
                long off, vaddr, filesz;
                if (is64) { off = p.getLong(8); vaddr = p.getLong(16); filesz = p.getLong(32); }
                else { off = p.getInt(4) & 0xffffffffL; vaddr = p.getInt(8) & 0xffffffffL; filesz = p.getInt(16) & 0xffffffffL; }
                if (type == 1) loads.add(new long[] { vaddr, off, filesz });
                else if (type == 2) { dynOff = off; dynSize = filesz; }
            }
            if (dynOff < 0) return;

            int entSize = is64 ? 16 : 8;
            long strtabVaddr = -1;
            List<long[]> names = new ArrayList<>();      // {tag, strOffset}
            byte[] e = new byte[entSize];
            for (long o = 0; o + entSize <= dynSize; o += entSize) {
                r.seek(dynOff + o); r.readFully(e);
                ByteBuffer d = ByteBuffer.wrap(e).order(bo);
                long tag = is64 ? d.getLong(0) : d.getInt(0);
                long val = is64 ? d.getLong(8) : (d.getInt(4) & 0xffffffffL);
                if (tag == 0) break;
                if (tag == 5) strtabVaddr = val;
                else if (tag == 1 || tag == 14) names.add(new long[] { tag, val });
            }
            if (strtabVaddr < 0) return;
            long strtabOff = -1;
            for (long[] l : loads) {
                if (strtabVaddr >= l[0] && strtabVaddr < l[0] + l[2]) { strtabOff = strtabVaddr - l[0] + l[1]; break; }
            }
            if (strtabOff < 0) return;

            for (long[] n : names) {
                long at = strtabOff + n[1];
                r.seek(at);
                StringBuilder sb = new StringBuilder();
                int c;
                while ((c = r.read()) > 0 && sb.length() < 256) sb.append((char) c);
                String name = sb.toString();
                String base = stripVersion(name);
                if (base == null) continue;
                // SONAME: always make it match the file name on disk. NEEDED: only when we can actually satisfy it.
                boolean ok = n[0] == 14 ? base.equals(f.getName()) : (new File(dir, base).isFile() || isSystem(base));
                if (!ok) continue;
                r.seek(at + base.length());
                r.write(0);
                log.append(f.getName()).append(n[0] == 14 ? ": SONAME " : ": NEEDED ").append(name).append(" -> ").append(base).append('\n');
            }
        } finally { r.close(); }
    }
}
