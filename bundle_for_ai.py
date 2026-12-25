#!/data/data/com.termux/files/usr/bin/python3
"""
bundle_for_ai.py — pack all project sources into one text file for AI review.

Usage:
    python3 bundle_for_ai.py                  # write PROJECT_BUNDLE.txt
    python3 bundle_for_ai.py -o mysrc.txt     # custom output name
    python3 bundle_for_ai.py --include-libs   # also include third_party/

Excludes (by default):
    build-android-termux/     build output
    third_party/              vendored deps (raylib, native_app_glue)
    .git/                     version control
    .cache/ .gradle/ .idea/   tool caches
    *.apk *.so *.o *.a *.dex  binaries
    *.bak *.bak2 *.bak3 ...   patch backups
    PROJECT_BUNDLE*.txt       previous bundles
"""
import argparse, os, sys, fnmatch
from datetime import datetime

# ---- Exclusion rules -------------------------------------------------------
EXCLUDE_DIRS = {
    "build-android-termux", "build-engine-android" , "dist" , "build-raylib-apk" , "third_party",
    ".git", ".gradle", ".idea", ".vscode", ".cache",
    "__pycache__", ".pytest_cache", "node_modules",
    "build", "dist", "out", ".mypy_cache",
}

EXCLUDE_FILE_GLOBS = [
    # binaries / artifacts
    "*.apk", "*.aab", "*.jar", "*.so", "*.a", "*.o", "*.obj",
    "*.dex", "*.class", "*.pyc", "*.pyo",
    # archives
    "*.zip", "*.tar", "*.tar.gz", "*.tgz", "*.7z", "*.rar",
    # images / audio (too big, not useful as text)
    "*.png", "*.jpg", "*.jpeg", "*.gif", "*.webp", "*.bmp", "*.ico",
    "*.wav", "*.mp3", "*.ogg", "*.flac", "*.m4a",
    # patch backups — but keep the ORIGINAL file
    "*.bak", "*.bak2", "*.bak3", "*.bak4", "*.bak5",
    "*.pre_buildfix", "*.pre_compilefix", "*.pre_manifest*",
    # previous bundles
    "PROJECT_BUNDLE*.txt", "*.bundle.txt",
    # logs
    "*.log", "*.tmp", "*.swp", "*.swo",
]

# ---- Only-include globs (allowlist) ---------------------------------------
# If a file matches one of these AND is not excluded above, include it.
INCLUDE_FILE_GLOBS = [
    # C/C++ sources and headers
    "*.c", "*.cc", "*.cpp", "*.cxx", "*.h", "*.hh", "*.hpp", "*.hxx", "*.inl",
    # build system
    "CMakeLists.txt", "*.cmake", "Makefile", "*.mk", "*.gradle", "*.gradle.kts",
    "gradle.properties", "settings.gradle", "settings.gradle.kts",
    # Java / Kotlin
    "*.java", "*.kt", "*.kts",
    # scripts
    "*.sh", "*.bash", "*.zsh", "*.py", "*.rb", "*.pl", "*.lua",
    # config / data
    "*.xml", "*.json", "*.yaml", "*.yml", "*.toml", "*.ini", "*.conf",
    "*.properties", "*.pro", "*.cfg",
    # docs
    "*.md", "*.txt", "*.rst", "README*", "LICENSE*", "CHANGELOG*",
    # misc that's likely text
    "*.gitignore", "*.gitattributes", "*.editorconfig",
]

# Directories whose files should ALWAYS be included (project metadata).
ALWAYS_INCLUDE_DIRS = {
    "android", "src", "app", "assets", "resources", "scripts", "tools",
}

# ---- Helpers --------------------------------------------------------------
def should_skip_dir(path, include_libs):
    name = os.path.basename(path.rstrip("/"))
    if name in EXCLUDE_DIRS:
        if include_libs and name == "third_party":
            return False
        return True
    return False

def should_include_file(path, include_libs):
    name = os.path.basename(path)
    rel = path  # already relative to root when called

    # Always-exclude globs first
    for g in EXCLUDE_FILE_GLOBS:
        if fnmatch.fnmatch(name, g):
            # Exception: build-android.sh.bak etc. — fine, they're excluded;
            # the real build-android.sh is kept.
            return False

    # Always include files under known source dirs
    parts = rel.replace("\\", "/").split("/")
    if any(p in ALWAYS_INCLUDE_DIRS for p in parts[:-1]):
        return True

    # Allowlist by extension
    for g in INCLUDE_FILE_GLOBS:
        if fnmatch.fnmatch(name, g):
            return True

    # Special names with no extension
    if name in {"Dockerfile", "Vagrantfile", "Procfile"}:
        return True

    # Anything else: skip (binary-ish, unknown)
    return False

def is_binary(path):
    """Return True if the file looks binary (NUL byte in first 4 KB)."""
    try:
        with open(path, "rb") as f:
            chunk = f.read(4096)
        return b"\x00" in chunk
    except OSError:
        return True

def read_text(path):
    """Read text with UTF-8, fall back to latin-1 to avoid crashes."""
    try:
        with open(path, "r", encoding="utf-8") as f:
            return f.read()
    except UnicodeDecodeError:
        with open(path, "r", encoding="latin-1") as f:
            return f.read()
    except OSError as e:
        return f"<<< could not read: {e} >>>"

def human_size(n):
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.1f} {unit}" if unit != "B" else f"{n} B"
        n /= 1024.0

# ---- Main -----------------------------------------------------------------
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-o", "--output", default="PROJECT_BUNDLE.txt")
    ap.add_argument("--include-libs", action="store_true",
                    help="also include third_party/ (raylib, glue)")
    ap.add_argument("--root", default=".", help="project root (default: cwd)")
    ap.add_argument("--max-file-kb", type=int, default=2048,
                    help="skip files larger than this (KB). default 2048")
    args = ap.parse_args()

    root = os.path.abspath(args.root)
    if not os.path.isdir(root):
        sys.exit(f"not a directory: {root}")

    out_path = os.path.join(root, args.output)
    max_bytes = args.max_file_kb * 1024

    # ---- Walk ----
    files = []          # list of (relpath, abspath, size)
    skipped = []        # list of (relpath, reason)
    total_bytes = 0

    for dirpath, dirnames, filenames in os.walk(root):
        # Sort for determinism
        dirnames.sort()
        filenames.sort()

        # Prune directories in-place (this is what os.walk respects)
        dirnames[:] = [d for d in dirnames
                       if not should_skip_dir(os.path.join(dirpath, d),
                                              args.include_libs)]

        for name in filenames:
            abspath = os.path.join(dirpath, name)
            relpath = os.path.relpath(abspath, root)

            # Never include the output file itself
            if os.path.abspath(abspath) == os.path.abspath(out_path):
                continue

            if not should_include_file(relpath, args.include_libs):
                continue

            try:
                st = os.stat(abspath)
            except OSError as e:
                skipped.append((relpath, f"stat failed: {e}"))
                continue

            if st.st_size > max_bytes:
                skipped.append((relpath, f"too large ({human_size(st.st_size)})"))
                continue

            if is_binary(abspath):
                skipped.append((relpath, "binary"))
                continue

            files.append((relpath, abspath, st.st_size))
            total_bytes += st.st_size

    # Group by top-level dir for readability
    def group_key(relpath):
        parts = relpath.split(os.sep)
        if len(parts) == 1:
            return ""          # root files first
        return parts[0]

    files.sort(key=lambda t: (group_key(t[0]), t[0]))

    # ---- Write ----
    now = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    with open(out_path, "w", encoding="utf-8") as out:
        out.write("=" * 78 + "\n")
        out.write("PROJECT BUNDLE FOR AI REVIEW\n")
        out.write("=" * 78 + "\n")
        out.write(f"Generated : {now}\n")
        out.write(f"Root      : {root}\n")
        out.write(f"Files     : {len(files)}\n")
        out.write(f"Total size: {human_size(total_bytes)}\n")
        if not args.include_libs:
            out.write("Excluded  : build-android-termux/, third_party/, "
                      "binaries, backups, caches\n")
        else:
            out.write("Excluded  : build-android-termux/, binaries, backups, caches\n")
        out.write("=" * 78 + "\n\n")

        # Table of contents
        out.write("TABLE OF CONTENTS\n")
        out.write("-" * 78 + "\n")
        current_group = None
        for i, (relpath, _, size) in enumerate(files, 1):
            g = group_key(relpath) or "(root)"
            if g != current_group:
                out.write(f"\n[{g}/]\n")
                current_group = g
            out.write(f"  {i:3d}. {relpath}  ({human_size(size)})\n")
        out.write("\n" + "=" * 78 + "\n\n")

        # File contents
        for i, (relpath, abspath, size) in enumerate(files, 1):
            out.write("=" * 78 + "\n")
            out.write(f"FILE {i}/{len(files)}: {relpath}\n")
            out.write(f"Size: {human_size(size)}\n")
            out.write("=" * 78 + "\n")
            text = read_text(abspath)
            out.write(text)
            # Ensure trailing newline
            if not text.endswith("\n"):
                out.write("\n")
            out.write("\n")

        # Skipped summary
        if skipped:
            out.write("=" * 78 + "\n")
            out.write("SKIPPED FILES\n")
            out.write("=" * 78 + "\n")
            for relpath, reason in skipped:
                out.write(f"  - {relpath}  ({reason})\n")

    print(f"Wrote {out_path}")
    print(f"  files included : {len(files)}")
    print(f"  files skipped  : {len(skipped)}")
    print(f"  total size     : {human_size(total_bytes)}")
    print()
    print("Next step: attach PROJECT_BUNDLE.txt to your AI conversation.")

if __name__ == "__main__":
    main()