#!/system/bin/sh
# ============================================================
#  gecko_migrate.sh v9
#  Fenix fix: DBs and tabs under files/
# ============================================================
SCRIPT_DIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd)"
if [ -z "$SCRIPT_DIR" ]; then
    SCRIPT_DIR="/data/local/tmp/browser_relay/scripts"
fi
. "${SCRIPT_DIR}/common.sh"

SRC="$1"
DST="$2"
# Optional feature flags supplied by the app:
#   $3 = copy Firefox Account state (plaintext or Nightly Keystore)
#   $4 = migrate extensions
#   $5 = migrate open tabs
#   $6 = Trestle package name (for the Keystore bridge class path)
#   $7 = Trestle base.apk path
MIGRATE_ACCOUNT="${3:-1}"
MIGRATE_EXTENSIONS="${4:-1}"
MIGRATE_TABS="${5:-1}"
MIGRATOR_PKG="${6:-com.browserrelay.app}"
MIGRATOR_APK="${7:-}"
BRIDGE_CLASS="com.browserrelay.app.core.FxaKeystoreBridge"

G_PROFILE=""
G_DATA_DIR=""

# Set by main() before the copy phases. Kept global so the helpers below can
# resolve per-file locations: Fenix keeps places/cookies under files/, while
# classic Firefox keeps them in the profile directory.
G_SRC_PROFILE=""
G_SRC_FILES=""
G_DST_PROFILE=""
G_DST_FILES=""
G_DST_DB_DIR=""

gecko_src_path() {
    local name="$1"
    if [ -n "$G_SRC_FILES" ] && [ -f "${G_SRC_FILES}/${name}" ]; then
        echo "${G_SRC_FILES}/${name}"
        return 0
    fi
    if [ -n "$G_SRC_PROFILE" ] && [ -f "${G_SRC_PROFILE}/${name}" ]; then
        echo "${G_SRC_PROFILE}/${name}"
        return 0
    fi
    return 1
}

gecko_dst_path() {
    local name="$1"
    if [ -n "$G_DST_DB_DIR" ] && [ -f "${G_DST_DB_DIR}/${name}" ]; then
        echo "${G_DST_DB_DIR}/${name}"
        return 0
    fi
    if [ -n "$G_DST_FILES" ] && [ -f "${G_DST_FILES}/${name}" ]; then
        echo "${G_DST_FILES}/${name}"
        return 0
    fi
    if [ -n "$G_DST_PROFILE" ] && [ -f "${G_DST_PROFILE}/${name}" ]; then
        echo "${G_DST_PROFILE}/${name}"
        return 0
    fi
    if [ -n "$G_DST_DB_DIR" ]; then
        echo "${G_DST_DB_DIR}/${name}"
        return 0
    fi
    if [ -n "$G_DST_FILES" ]; then
        echo "${G_DST_FILES}/${name}"
        return 0
    fi
    echo "${G_DST_PROFILE}/${name}"
}

# Fenix stores its own settings in fenix_preferences.xml. Keep the account
# flag in sync with the account state we actually wrote, otherwise the account
# card can say "signed out" while the encrypted/plain state is present.
gecko_set_pref_bool() {
    local file="$1" key="$2" value="$3"
    [ -f "$file" ] || return 1
    if grep -q "name=\"${key}\"" "$file" 2>/dev/null; then
        # Basic sed syntax only: some Android su shells ship an old toybox sed
        # without -E, and a failed patch would leave the UI showing signed out.
        sed -i "s#name=\"${key}\" value=\"[^\"]*\"#name=\"${key}\" value=\"${value}\"#" \
            "$file" 2>/dev/null || true
    elif grep -q '<map */>' "$file" 2>/dev/null; then
        sed -i "s#<map */>#<map>\n    <boolean name=\"${key}\" value=\"${value}\" />\n</map>#" \
            "$file" 2>/dev/null || true
    else
        sed -i "s#</map>#    <boolean name=\"${key}\" value=\"${value}\" />\n</map>#" \
            "$file" 2>/dev/null || true
    fi
}

gecko_pref_has_true() {
    local file="$1" key="$2"
    [ -f "$file" ] || return 1
    grep -Eq "<boolean name=\"${key}\" value=\"true\" ?/>" "$file" 2>/dev/null
}

# Firefox-family targets can read the source package's settings file after a
# rename. Third-party Gecko forks (for example Clint Gecko) have their own
# settings keys and their own first-run state; copying a Fenix settings file
# over them wipes setup_complete, profile_ext_* and toolbar preferences.
is_firefox_family_target() {
    case "$1" in
        org.mozilla.firefox|org.mozilla.firefox_beta|org.mozilla.firefox_nightly|\
        org.mozilla.fenix|org.mozilla.fenix.nightly|org.mozilla.focus|org.mozilla.klar|\
        org.mozilla.fennec_fdroid|org.torproject.torbrowser|\
        org.torproject.torbrowser_alpha|us.spotco.fennec_dos)
            return 0
            ;;
    esac
    return 1
}

cleanup_fxa_temp() {
    rm -f "${WORK_DIR}/.fxa_plain_"* "${WORK_DIR}/.fxa_bridge_"* 2>/dev/null || true
}

gecko_bridge_output_ok() {
    [ -s "$1" ] && grep -q 'name="fxaState">[^<]' "$1" 2>/dev/null
}

# Resolve Trestle's installed base APK. The app passes this explicitly; pm is
# only a fallback for a manually-run script or a stale invocation.
gecko_bridge_apk() {
    local apk="$MIGRATOR_APK"
    if [ -n "$apk" ] && [ -f "$apk" ]; then
        echo "$apk"
        return 0
    fi

    apk=$(pm path "$MIGRATOR_PKG" 2>/dev/null | sed -n 's/^package://p' | head -n 1 | tr -d '\r')
    if [ -n "$apk" ] && [ -f "$apk" ]; then
        echo "$apk"
        return 0
    fi

    apk=$(cmd package path "$MIGRATOR_PKG" 2>/dev/null | sed -n 's/^package://p' | head -n 1 | tr -d '\r')
    if [ -n "$apk" ] && [ -f "$apk" ]; then
        echo "$apk"
        return 0
    fi

    apk=$(find /data/app -name base.apk -path "*${MIGRATOR_PKG}*" 2>/dev/null | head -n 1)
    if [ -n "$apk" ] && [ -f "$apk" ]; then
        echo "$apk"
        return 0
    fi

    return 1
}

# Decrypt Nightly's Keystore-backed fxaState through Trestle's helper. The
# helper runs as root inside app_process, reads the encrypted XML from stdin,
# drops to the source browser's UID, and writes the target fxaAppState.xml to a
# root-only temporary file. It never prints the account token or the key.
#
# Prints the plaintext XML path on success. All human-readable output goes to
# the log (stderr), so command substitution only captures the path.
gecko_decrypt_firefox_account() {
    local encrypted="$1"
    local source_uid="$2"
    local alias="$3"

    [ -f "$encrypted" ] || return 1
    [ -n "$source_uid" ] || return 1

    local apk
    apk=$(gecko_bridge_apk)
    if [ -z "$apk" ]; then
        log_warn "Keystore bridge: Trestle APK path not found"
        return 1
    fi

    local app_process=""
    for p in /system/bin/app_process /system/bin/app_process64 /system/bin/app_process32; do
        if [ -x "$p" ]; then
            app_process="$p"
            break
        fi
    done
    if [ -z "$app_process" ]; then
        log_warn "Keystore bridge: app_process is not available"
        return 1
    fi

    local out="${WORK_DIR}/.fxa_plain_$$.xml"
    local err="${WORK_DIR}/.fxa_bridge_$$.err"
    rm -f "$out" "$err" 2>/dev/null
    local old_umask
    old_umask=$(umask)
    umask 077
    : > "$out"
    chmod 600 "$out" 2>/dev/null

    log_info "Keystore bridge: decrypting under source UID ${source_uid}"
    local rc=1
    local strategy="root app_process"
    local su_bin=""
    su_bin=$(command -v su 2>/dev/null)

    # Primary path: app_process is already root. The helper reads stdin and
    # then drops to the source UID itself, so the account file never has to be
    # readable by the dropped process.
    : > "$out"
    CLASSPATH="$apk" ANDROID_DATA=/data ANDROID_ROOT=/system \
        "$app_process" /system/bin "$BRIDGE_CLASS" \
        --uid "$source_uid" --alias "$alias" --out "$out" \
        < "$encrypted" 2>"$err"
    rc=$?

    # Fallback 1: some root profiles deny setuid() but allow `su <uid>`.
    # app_process runs already switched; the helper skips its own setuid.
    if ! gecko_bridge_output_ok "$out" && [ -n "$su_bin" ]; then
        strategy="su ${source_uid}"
        : > "$out"
        chown "${source_uid}:${source_uid}" "$out" 2>/dev/null || true
        chmod 600 "$out" 2>/dev/null || true
        printf '\n--- bridge fallback: su %s ---\n' "$source_uid" >> "$err"
        "$su_bin" "$source_uid" -c \
            "CLASSPATH='$apk' ANDROID_DATA=/data ANDROID_ROOT=/system $app_process /system/bin $BRIDGE_CLASS --uid $source_uid --no-drop --alias $alias --out $out" \
            < "$encrypted" >> "$err" 2>&1
        rc=$?
    fi

    # Fallback 2: switch to a normal app SELinux domain before executing. This
    # can help on root managers that allow su -Z but not root app_process.
    if ! gecko_bridge_output_ok "$out" && [ -n "$su_bin" ]; then
        strategy="su -Z untrusted_app ${source_uid}"
        : > "$out"
        printf '\n--- bridge fallback: su -Z untrusted_app %s ---\n' "$source_uid" >> "$err"
        "$su_bin" -Z "u:r:untrusted_app:s0" "$source_uid" -c \
            "CLASSPATH='$apk' ANDROID_DATA=/data ANDROID_ROOT=/system $app_process /system/bin $BRIDGE_CLASS --uid $source_uid --no-drop --alias $alias --out $out" \
            < "$encrypted" >> "$err" 2>&1
        rc=$?
    fi

    # Fallback 3: app_process unavailable; dalvikvm uses the same runtime and
    # can run the helper directly.
    if ! gecko_bridge_output_ok "$out" && command -v dalvikvm >/dev/null 2>&1; then
        strategy="root dalvikvm"
        : > "$out"
        printf '\n--- bridge fallback: dalvikvm ---\n' >> "$err"
        CLASSPATH="$apk" ANDROID_DATA=/data ANDROID_ROOT=/system \
            dalvikvm -cp "$apk" "$BRIDGE_CLASS" \
            --uid "$source_uid" --alias "$alias" --out "$out" \
            < "$encrypted" >> "$err" 2>&1
        rc=$?
    fi

    umask "$old_umask"

    if gecko_bridge_output_ok "$out"; then
        log_ok "Keystore bridge: account decrypted (${strategy})"
        rm -f "$err" 2>/dev/null
        printf '%s\n' "$out"
        return 0
    fi

    log_warn "Keystore bridge exited with code ${rc}; account was not unlocked"
    if [ -f "$err" ]; then
        local detail
        detail=$(head -c 1200 "$err" 2>/dev/null | tr '\n\r' '  ')
        [ -n "$detail" ] && log_warn "Keystore bridge detail: $detail"
    fi
    rm -f "$out" "$err" 2>/dev/null
    return 1
}

# ============================================================
#  DATA DIRECTORY + PROFILE DISCOVERY
# ============================================================
resolve_data_dir() {
    local pkg="$1"
    G_DATA_DIR=""
    G_DATA_DIR=$(find_data_dir "$pkg")
    if [ -z "$G_DATA_DIR" ]; then
        log_error "Data directory not found: $pkg"
        return 1
    fi
    log_ok "Data directory: $G_DATA_DIR"
    return 0
}

# Pick the profile Firefox actually uses. The first Path= entry is not
# necessarily the active profile after an update or a beta/nightly switch.
# Prefer [Install*] Default=, then the [ProfileN] marked Default=1, then the
# profile whose places.sqlite was modified most recently.
gecko_profile_from_ini() {
    local ini="$1" mozilla="$2"
    [ -f "$ini" ] || return 1

    local inst def candidate
    inst=$(awk '
        /^\[/ { sec=$0; next }
        sec ~ /^\[Install/ && /^Default=/ { sub(/^Default=/, ""); print; exit }
    ' "$ini" 2>/dev/null)
    def=$(awk '
        /^\[/ { sec=$0; path=""; next }
        /^Path=/ { path=substr($0, 6) }
        sec ~ /^\[Profile[0-9]+\]/ && /^Default=1$/ { print path; exit }
    ' "$ini" 2>/dev/null)

    for candidate in "$inst" "$def"; do
        [ -n "$candidate" ] || continue
        case "$candidate" in
            /*)
                if [ -d "$candidate" ]; then
                    printf '%s\n' "$candidate"
                    return 0
                fi
                ;;
            *)
                if [ -d "${mozilla}/${candidate}" ]; then
                    printf '%s\n' "${mozilla}/${candidate}"
                    return 0
                fi
                ;;
        esac
    done

    local best="" best_t=0 d t
    for d in "$mozilla"/*/; do
        [ -d "$d" ] || continue
        t=0
        [ -f "${d}places.sqlite" ] && t=$(stat -c %Y "${d}places.sqlite" 2>/dev/null || echo 0)
        if [ "$t" -gt "$best_t" ] 2>/dev/null; then
            best_t="$t"
            best="${d%/}"
        fi
    done
    [ -n "$best" ] && printf '%s\n' "$best" && return 0
    return 1
}

# Old Trestle builds created migrator.<timestamp>.default profiles without
# the browser's consent. Trust such a profile only after Firefox/Gecko has
# written its startup markers (times.json or compatibility.ini). Profiles
# created by the browser itself are trusted.
gecko_profile_initialized() {
    local profile="$1"
    case "$(basename "$profile")" in
        migrator.*)
            # Trestle-created fallback from an older build: only trust it once
            # the browser itself has written its startup markers.
            [ -f "${profile}/times.json" ] || [ -f "${profile}/compatibility.ini" ]
            ;;
        *)
            return 0
            ;;
    esac
}

find_gecko_profile() {
    local pkg="$1"
    G_PROFILE=""

    resolve_data_dir "$pkg"
    if [ -z "$G_DATA_DIR" ]; then return 1; fi

    local dd="$G_DATA_DIR"

    # 1. Search for profile under files/mozilla/
    local mozilla_dir="$dd/files/mozilla"
    if [ -d "$mozilla_dir" ]; then
        log_info "files/mozilla/ found"

        if [ -f "$mozilla_dir/profiles.ini" ]; then
            local ini_profile
            ini_profile=$(gecko_profile_from_ini "$mozilla_dir/profiles.ini" "$mozilla_dir" 2>/dev/null)
            if [ -n "$ini_profile" ] && [ -d "$ini_profile" ]; then
                G_PROFILE="$ini_profile"
                log_ok "Profile (profiles.ini): $G_PROFILE"
                return 0
            fi
        fi

        for d in "$mozilla_dir"/*/; do
            [ ! -d "$d" ] && continue
            local dname=$(basename "$d")
            case "$dname" in
                *.default*|*.svc*|*.release*|*.nightly*)
                    G_PROFILE="${d%/}"
                    log_ok "Profile (glob): $G_PROFILE"
                    return 0
                    ;;
            esac
        done

        for d in "$mozilla_dir"/*/; do
            [ -d "$d" ] || continue
            # Ignore shared Gecko directories such as crashreports/ or
            # datareporting/. Only a directory with profile files is a profile.
            if [ -f "${d}prefs.js" ] || [ -f "${d}times.json" ] || \
               [ -f "${d}places.sqlite" ] || [ -f "${d}extensions.json" ] || \
               [ -f "${d}compatibility.ini" ]; then
                G_PROFILE="${d%/}"
                log_warn "Profile (first directory): $G_PROFILE"
                return 0
            fi
        done
    fi

    # 2. Broad search. Do not mistake files/ for a profile: Fenix keeps
    # places.sqlite in files/, but profiles live in files/mozilla/<name>.
    if [ -d "$dd/files" ]; then
        local found parent
        for found in $(find "$dd/files" -name "places.sqlite" -type f 2>/dev/null); do
            parent=$(dirname "$found")
            case "$parent" in
                "$dd/files"|"$mozilla_dir") continue ;;
            esac
            G_PROFILE="$parent"
            log_ok "Profile (find): $G_PROFILE"
            return 0
        done
    fi

    log_warn "PROFILE NOT FOUND: $pkg (discovery probe)"
    return 1
}

# Mark a fresh Clint install as set up before launching it to create its
# profile. SetupActivity never initializes GeckoRuntime, so without this the
# browser can stay on the intro screen and MainActivity will not open the
# migrated profile on the next launch.
clint_skip_setup() {
    local pkg="$1"
    [ "$pkg" = "com.jhaiian.clint.gecko" ] || return 0
    [ -n "$G_DATA_DIR" ] || return 0
    local sp="${G_DATA_DIR}/shared_prefs"
    local f="${sp}/${pkg}_preferences.xml"
    mkdir -p "$sp" 2>/dev/null

    if [ ! -f "$f" ]; then
        cat > "$f" <<'PREFEOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="setup_complete" value="true" />
    <boolean name="setup_notifications_asked" value="true" />
</map>
PREFEOF
        log_ok "Created Clint settings and skipped first-run setup"
    else
        gecko_set_pref_bool "$f" "setup_complete" "true"
        gecko_set_pref_bool "$f" "setup_notifications_asked" "true"
        log_ok "Skipped Clint first-run setup"
    fi

    local uid
    uid=$(get_uid "$pkg" 2>/dev/null)
    if [ -n "$uid" ]; then
        fix_perms "$sp" "$uid"
    fi
}

ensure_dst_profile() {
    local pkg="$1"

    find_gecko_profile "$pkg"
    if [ -n "$G_PROFILE" ] && gecko_profile_initialized "$G_PROFILE"; then
        log_ok "Target profile exists: $G_PROFILE"
        return 0
    fi
    if [ -n "$G_PROFILE" ]; then
        log_warn "Target profile exists but the browser has not initialized it: $G_PROFILE"
    fi

    clint_skip_setup "$pkg"
    log_info "Target profile missing or not initialized, starting browser..."
    local attempt=1
    while [ "$attempt" -le 3 ]; do
        local intent
        intent=$(cmd package resolve-activity --brief "$pkg" 2>/dev/null | tail -1)
        if [ -n "$intent" ]; then
            am start -n "$intent" >/dev/null 2>&1
        else
            log_info "Starting with monkey (attempt $attempt)"
            monkey -p "$pkg" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
        fi
        sleep 9
        stop_pkg "$pkg"
        sleep 2

        find_gecko_profile "$pkg"
        if [ -n "$G_PROFILE" ] && gecko_profile_initialized "$G_PROFILE"; then
            log_ok "Clean profile created: $G_PROFILE"
            return 0
        fi
        attempt=$((attempt + 1))
    done

    # Do not write into a synthetic profile. Firefox-family browsers select
    # profiles through profiles.ini and may create a brand-new profile on the
    # next launch, leaving the synthetic directory unused. That is exactly how
    # extensions and history appear to "disappear" after a migration.
    G_PROFILE=""
    log_error "TARGET PROFILE NOT INITIALIZED: $pkg"
    log_error "Open $pkg once and finish its first-run/setup screen, then run this migration again."
    log_error "Trestle stopped before copying data into an unused profile."
    return 1
}

# Replace a pref.js value. Used for extension scopes, where the target
# must allow extensions copied from another browser's profile.
gecko_put_pref() {
    local file="$1" key="$2" value="$3"
    [ -f "$file" ] || touch "$file" 2>/dev/null
    local tmp="${file}.tmp.$$"
    grep -v "\"${key}\"" "$file" > "$tmp" 2>/dev/null || true
    printf 'user_pref("%s", %s);\n' "$key" "$value" >> "$tmp"
    mv -f "$tmp" "$file"
}

# Clint Gecko remembers which extension IDs are enabled for each
# WebProfile in its default SharedPreferences (profile_ext_*). A target that
# was opened before the migration has that set empty, and Clint then disables
# every extension imported into its profile on the next start. Remove the
# stale gate so Clint snapshots the live (migrated) extension list instead.
reset_clint_extension_gate() {
    [ "$DST" = "com.jhaiian.clint.gecko" ] || return 0
    local sp="${G_DATA_DIR}/shared_prefs"
    [ -d "$sp" ] || return 0
    local f
    for f in "$sp"/*.xml; do
        [ -f "$f" ] || continue
        grep -q 'profile_ext_' "$f" 2>/dev/null || continue
        sed -i \
            -e '/<set name="profile_ext_[^"]*"[^>]*\/>/d' \
            -e '/<set name="profile_ext_[^"]*">/,/<\/set>/d' \
            "$f" 2>/dev/null
        log_ok "Reset Clint extension gate: $(basename "$f")"
    done
}

# A fresh Clint install normally blocks on SetupActivity. Trestle may have
# launched it once to create the Gecko profile, so the setup_complete flag can
# still be false when the migration finishes. Preserve the target's existing
# settings file and mark setup complete so the next launch opens MainActivity,
# where GeckoRuntime and the migrated profile are actually used.
prepare_clint_target() {
    clint_skip_setup "$DST"
    if [ "$MIGRATE_EXTENSIONS" = "1" ]; then
        reset_clint_extension_gate
    fi
}

# ============================================================
#  MAIN FLOW
# ============================================================
main() {
    log_init
    : > "$MERGE_MANIFEST" 2>/dev/null || true
    chmod 600 "$MERGE_MANIFEST" 2>/dev/null || true
    # Keep decrypted account material from lingering if the script is
    # interrupted between the bridge and the target copy.
    trap 'export_log; cleanup_fxa_temp' EXIT

    log_info "============================================"
    log_info "  Gecko Migration v9 (Fenix compatible)"
    log_info "  Source: $SRC"
    log_info "  Target: $DST"
    log_info "  Options: account=$MIGRATE_ACCOUNT extensions=$MIGRATE_EXTENSIONS tabs=$MIGRATE_TABS"
    log_info "  Android: $(getprop ro.build.version.release 2>/dev/null) (SDK $(getprop ro.build.version.sdk 2>/dev/null))"
    log_info "  UID: $(id 2>/dev/null)"
    log_info "  SELinux: $(getenforce 2>/dev/null || echo unknown)"
    log_info "============================================"

    check_root
    check_package "$SRC" || exit 1
    check_package "$DST" || exit 1

    stop_pkg "$DST"

    # ==== PHASE 0: Discovery ====
    log_info "PHASE 0: DISCOVERY"

    # Fenix writes its live tab session from onStop(). Do this before reading
    # the source profile so tabs opened in the last autosave interval are kept.
    graceful_stop_pkg "$SRC"

    find_gecko_profile "$SRC"
    local src_profile="$G_PROFILE"
    local src_dd="$G_DATA_DIR"
    local src_files="$src_dd/files"

    if [ -z "$src_profile" ]; then
        log_error "SOURCE PROFILE NOT FOUND!"
        exit 1
    fi
    log_ok "Source profile: $src_profile"
    log_ok "Source files: $src_files"
    log_info "Source UID: $(get_uid "$SRC") Target UID: $(get_uid "$DST")"
    local src_name=$(basename "$src_profile")

    local ini="${src_files}/mozilla/profiles.ini"
    if [ -f "$ini" ]; then
        log_info "Source profiles.ini:"
        while IFS= read -r line; do
            log_info "  ini| $line"
        done < "$ini"
    fi
    log_info "Source key files:"
    for n in places.sqlite cookies.sqlite tabs.sqlite prefs.js extensions.json; do
        for d in "$src_files" "$src_profile"; do
            if [ -f "${d}/${n}" ]; then
                log_info "  $(stat -c %s "${d}/${n}" 2>/dev/null || echo '?') bytes  ${d}/${n}"
                break
            fi
        done
    done

    check_disk "$src_files"

    # ==== PHASE 1: Target Profile ====
    log_info "PHASE 1: TARGET PROFILE"

    if ! ensure_dst_profile "$DST"; then
        log_error "TARGET PROFILE NOT READY: no usable profile was created by $DST."
        exit 1
    fi
    local dst_profile="$G_PROFILE"
    local dst_dd="$G_DATA_DIR"
    local dst_files="$dst_dd/files"

    if [ -z "$dst_profile" ]; then
        log_error "TARGET PROFILE NOT READY!"
        exit 1
    fi
    log_ok "Target profile: $dst_profile"
    log_ok "Target files: $dst_files"
    local dst_name=$(basename "$dst_profile")

    local dst_ini="${dst_files}/mozilla/profiles.ini"
    if [ -f "$dst_ini" ]; then
        log_info "Target profiles.ini:"
        while IFS= read -r line; do
            log_info "  ini| $line"
        done < "$dst_ini"
    fi
    log_info "Target key files:"
    for n in places.sqlite cookies.sqlite tabs.sqlite prefs.js extensions.json; do
        for d in "$dst_files" "$dst_profile"; do
            if [ -f "${d}/${n}" ]; then
                log_info "  $(stat -c %s "${d}/${n}" 2>/dev/null || echo '?') bytes  ${d}/${n}"
                break
            fi
        done
    done

    G_SRC_PROFILE="$src_profile"
    G_SRC_FILES="$src_files"
    G_DST_PROFILE="$dst_profile"
    G_DST_FILES="$dst_files"

    # Fenix stores its databases in files/; classic Gecko stores them in the
    # profile. Follow whichever layout the target already uses.
    if [ -f "${dst_files}/places.sqlite" ]; then
        G_DST_DB_DIR="$dst_files"
    elif [ -f "${dst_profile}/places.sqlite" ]; then
        G_DST_DB_DIR="$dst_profile"
    else
        G_DST_DB_DIR="$dst_files"
    fi
    log_info "Target database directory: $G_DST_DB_DIR"

    # Backup
    log_info "Backing up target..."
    mkdir -p "${BACKUP_DIR}/target_files" 2>/dev/null
    if ! cp -rf "$dst_files/." "${BACKUP_DIR}/target_files/" 2>/dev/null; then
        log_error "Target backup failed; migration aborted before changing the target"
        exit 1
    fi
    mkdir -p "${BACKUP_DIR}/target_shared_prefs" 2>/dev/null
    cp -rf "${dst_dd}/shared_prefs/." "${BACKUP_DIR}/target_shared_prefs/" 2>/dev/null || true
    save_manifest "$DST" "GECKO" "$dst_profile" "$dst_dd" "" "files"
    log_ok "Backup: $BACKUP_DIR"

    stop_pkg "$DST"
    sleep 1

    # ==== PHASE 2: Fenix files/ Level DBs ====
    log_info "PHASE 2: FILES-LEVEL DATA"

    # --- places.sqlite (History + Bookmarks) ---
    # Merge instead of replace: the target's own history and bookmarks must
    # survive a migration. The source copy is staged next to the target and
    # merged by the app once the shell phase has finished.
    local src_places dst_places
    src_places=$(gecko_src_path "places.sqlite" 2>/dev/null || true)
    if [ -n "$src_places" ]; then
        dst_places=$(gecko_dst_path "places.sqlite")
        log_info "places.sqlite: $src_places -> $dst_places"
        stage_gecko_merge_db "$src_places" "$dst_places" "places"
    fi

    # --- logins.json + key4.db (Passwords) ---
    local src_file dst_file
    for name in logins.json key4.db; do
        src_file=$(gecko_src_path "$name" 2>/dev/null || true)
        if [ -n "$src_file" ]; then
            dst_file=$(gecko_dst_path "$name")
            if [ "$name" = "key4.db" ]; then
                copy_db_with_sidecars "$src_file" "$dst_file" "$name"
            else
                safe_cp "$src_file" "$dst_file" "$name"
            fi
        fi
    done

    # --- Open tabs (optional) ---
    if [ "$MIGRATE_TABS" = "1" ]; then
    # --- tabs.sqlite (Tabs) ---
    src_file=$(gecko_src_path "tabs.sqlite" 2>/dev/null || true)
    if [ -n "$src_file" ]; then
        dst_file=$(gecko_dst_path "tabs.sqlite")
        copy_db_with_sidecars "$src_file" "$dst_file" "tabs.sqlite"
    fi

    # --- Open-tab session storage (Fenix/Firefox Android) ---
    # tabs.sqlite is not the live tab session. Fenix stores the open-tab
    # session in mozilla_components_session_storage_gecko.json, and some
    # builds also have sessionstore.jsonlz4. Without these files the target
    # starts with an empty tab tray even though tabs.sqlite was copied.
    #
    # The old v5 script skipped this file because an old Iceraven/Gecko build
    # crashed on a mismatched JSON schema. Keep the guard for those legacy
    # targets, but copy it for current Fenix/Firefox Beta profiles.
    local session_skip=0
    case "$SRC $DST" in
        *iceraven*|*Iceraven*|*fennec*|*Fennec*|*tor*|*Tor*) session_skip=1 ;;
    esac

    # Install the source session only after it has been validated on the
    # source side. The previous flow deleted the target first and then checked
    # whether the source file existed, so a source without tabs (or a failed
    # copy) destroyed the target's open tabs with no way back.
    if [ "$session_skip" -eq 1 ]; then
        log_warn "Open-tab session JSON skipped for legacy Gecko target; target tabs preserved"
    else
        local src_session="${src_files}/mozilla_components_session_storage_gecko.json"
        [ -f "$src_session" ] || src_session="${src_profile}/mozilla_components_session_storage_gecko.json"
        local dst_session="${dst_files}/mozilla_components_session_storage_gecko.json"
        local session_backup="${BACKUP_DIR}/target_session"
        local installed=0

        if [ -f "$src_session" ] && [ -s "$src_session" ]; then
            if grep -q "sessionStateTuples" "$src_session" 2>/dev/null; then
                mkdir -p "$session_backup" 2>/dev/null
                [ -f "$dst_session" ] && \
                    cp -f "$dst_session" "${session_backup}/mozilla_components_session_storage_gecko.json" 2>/dev/null || true
                [ -f "${dst_session}.bak" ] && \
                    cp -f "${dst_session}.bak" "${session_backup}/mozilla_components_session_storage_gecko.json.bak" 2>/dev/null || true

                local staged="${dst_session}.trestle-new"
                rm -f "$staged" 2>/dev/null
                if cp -f "$src_session" "$staged" 2>/dev/null; then
                    sed -i "s|${src_dd}|${dst_dd}|g; s|${src_profile}|${dst_profile}|g" \
                        "$staged" 2>/dev/null || true
                fi
                if [ -f "$staged" ] && grep -q "sessionStateTuples" "$staged" 2>/dev/null; then
                    if mv -f "$staged" "$dst_session" 2>/dev/null; then
                        installed=1
                        log_ok "Open-tab session installed and validated"
                    fi
                fi
                rm -f "$staged" 2>/dev/null
                if [ "$installed" -ne 1 ]; then
                    log_warn "Open-tab session could not be staged; target tabs preserved"
                fi
            else
                log_warn "Source open-tab session has no sessionStateTuples; target tabs preserved"
            fi
        else
            log_info "Open-tab session storage not present in source; target tabs preserved"
        fi

        # Fallback for builds that still use a jsonlz4 sessionstore. Same rule:
        # never delete the target before the replacement is staged and valid.
        local src_store="${src_profile}/sessionstore.jsonlz4"
        local dst_store="${dst_profile}/sessionstore.jsonlz4"
        if [ "$installed" -eq 0 ] && [ -f "$src_store" ] && [ -s "$src_store" ]; then
            mkdir -p "$session_backup" 2>/dev/null
            [ -f "$dst_store" ] && \
                cp -f "$dst_store" "${session_backup}/sessionstore.jsonlz4" 2>/dev/null || true
            local staged_store="${dst_store}.trestle-new"
            rm -f "$staged_store" 2>/dev/null
            if cp -f "$src_store" "$staged_store" 2>/dev/null && \
               [ "$(stat -c %s "$staged_store" 2>/dev/null || echo 0)" -gt 0 ]; then
                if mv -f "$staged_store" "$dst_store" 2>/dev/null; then
                    installed=1
                    rm -rf "${dst_profile}/sessionstore-backups" 2>/dev/null
                    log_ok "sessionstore.jsonlz4 installed and validated"
                fi
            fi
            rm -f "$staged_store" 2>/dev/null
            [ "$installed" -eq 1 ] || log_warn "sessionstore.jsonlz4 could not be staged; target tabs preserved"
        fi
    fi
    else
        log_info "Open-tab migration disabled; target tabs preserved"
    fi

    # --- push.sqlite ---
    src_file=$(gecko_src_path "push.sqlite" 2>/dev/null || true)
    if [ -n "$src_file" ]; then
        dst_file=$(gecko_dst_path "push.sqlite")
        copy_db_with_sidecars "$src_file" "$dst_file" "push.sqlite"
    fi

    # --- Other files-level files ---
    for f in "nimbus_messages_metadata.json" "profileInstalled" "mozilla_components_service_mars_tiles.json"; do
        safe_cp "${src_files}/${f}" "${dst_files}/${f}" "$f"
    done

    # ==== PHASE 3: Profile-Level Data ====
    log_info "PHASE 3: PROFILE-LEVEL DATA"

    # Database-like files that cannot be merged safely yet are still replaced;
    # the pre-migration backup keeps the old copy. places/cookies/formhistory
    # use the merge path below so the target's own data survives.
    for f in \
        favicons.sqlite \
        cert9.db content-prefs.sqlite \
        webappsstore.sqlite \
    ; do
        src_file=$(gecko_src_path "$f" 2>/dev/null || true)
        if [ -n "$src_file" ]; then
            dst_file=$(gecko_dst_path "$f")
            copy_db_with_sidecars "$src_file" "$dst_file" "$f"
        fi
    done

    # --- cookies.sqlite + formhistory.sqlite + permissions.sqlite (merged) ---
    for f in cookies.sqlite formhistory.sqlite permissions.sqlite; do
        src_file=$(gecko_src_path "$f" 2>/dev/null || true)
        if [ -n "$src_file" ]; then
            dst_file=$(gecko_dst_path "$f")
            case "$f" in
                cookies.sqlite) stage_gecko_merge_db "$src_file" "$dst_file" "cookies" ;;
                formhistory.sqlite) stage_gecko_merge_db "$src_file" "$dst_file" "formhistory" ;;
                permissions.sqlite) stage_gecko_merge_db "$src_file" "$dst_file" "permissions" ;;
            esac
        fi
    done

    # ==== PHASE 4: Extensions ====
    log_info "PHASE 4: EXTENSION MIGRATION"

    if [ "$MIGRATE_EXTENSIONS" = "1" ]; then
    # Most Fenix builds keep extensions in the active profile. A few builds
    # and old forks keep the same files under files/ instead. Always install
    # the package into the target profile, and mirror a files/-root source
    # into the target files/ root as well so absolute paths in extensions.json
    # resolve in both layouts.
    local src_ext_root="$src_profile"
    local dst_ext_root="$dst_profile"
    local mirror_files=0
    # Pick the root that actually contains XPI packages. Some forks keep an
    # empty extensions.json in the profile while the real add-ons (and their
    # manifest) live under files/. Preferring the profile there silently
    # migrated zero extensions.
    local profile_xpi=0 files_xpi=0
    if [ -d "${src_profile}/extensions" ]; then
        profile_xpi=$(find "${src_profile}/extensions" -maxdepth 1 -type f -name '*.xpi' 2>/dev/null | wc -l)
    fi
    if [ -d "${src_files}/extensions" ]; then
        files_xpi=$(find "${src_files}/extensions" -maxdepth 1 -type f -name '*.xpi' 2>/dev/null | wc -l)
    fi
    if [ "$files_xpi" -gt 0 ] && [ "$profile_xpi" -eq 0 ]; then
        src_ext_root="$src_files"
        mirror_files=1
        log_info "Extensions found under files/; installing into the target profile and files/"
    elif [ ! -d "${src_profile}/extensions" ] && [ ! -f "${src_profile}/extensions.json" ] && \
       { [ -d "${src_files}/extensions" ] || [ -f "${src_files}/extensions.json" ]; }; then
        src_ext_root="$src_files"
        mirror_files=1
        log_info "Extensions found under files/; installing into the target profile and files/"
    fi

    # Keep the pre-migration target manifest. Kotlin merges target-only
    # entries (including Firefox's built-in components) back after the copy
    # instead of letting the source manifest erase them.
    for ej in "${dst_profile}/extensions.json" "${dst_files}/extensions.json"; do
        if [ -f "$ej" ]; then
            cp -f "$ej" "${ej}.trestle-target" 2>/dev/null || true
        fi
    done

    safe_cp "${src_ext_root}/extensions" "${dst_profile}/extensions" "extensions/"
    safe_cp "${src_ext_root}/extensions.json" "${dst_profile}/extensions.json" "extensions.json"
    safe_cp "${src_ext_root}/extension-preferences.json" "${dst_profile}/extension-preferences.json" "extension-preferences.json"
    safe_cp "${src_ext_root}/browser-extension-data" "${dst_profile}/browser-extension-data" "browser-extension-data/"

    if [ "$mirror_files" = "1" ]; then
        safe_cp "${src_files}/extensions" "${dst_files}/extensions" "extensions/ (files mirror)"
        safe_cp "${src_files}/extensions.json" "${dst_files}/extensions.json" "extensions.json (files mirror)"
        safe_cp "${src_files}/extension-preferences.json" "${dst_files}/extension-preferences.json" "extension-preferences.json (files mirror)"
        safe_cp "${src_files}/browser-extension-data" "${dst_files}/browser-extension-data" "browser-extension-data/ (files mirror)"
        # The manifest may live under files/ while its per-extension data is
        # still in the profile. Copy the profile copy too when it exists.
        safe_cp "${src_profile}/extension-preferences.json" "${dst_profile}/extension-preferences.json" "extension-preferences.json (profile)"
        safe_cp "${src_profile}/browser-extension-data" "${dst_profile}/browser-extension-data" "browser-extension-data/ (profile)"
    fi

    if [ -f "${src_profile}/storage-sync-v2.sqlite" ]; then
        safe_cp "${src_profile}/storage-sync-v2.sqlite" "${dst_profile}/storage-sync-v2.sqlite" "storage-sync (profile)"
    fi
    if [ -f "${src_files}/storage-sync-v2.sqlite" ]; then
        safe_cp "${src_files}/storage-sync-v2.sqlite" "${dst_files}/storage-sync-v2.sqlite" "storage-sync (files/)"
    fi

    # extensions.json path patching. Paths may be written with either
    # /data/data or /data/user/0, and the profile directory name differs
    # between source and target. Patch the profile segment globally so a
    # path under /data/user/0 is not left pointing at the source profile.
    local ext_jsons="${dst_profile}/extensions.json"
    if [ "$mirror_files" = "1" ]; then
        ext_jsons="$ext_jsons ${dst_files}/extensions.json"
    fi
    for ej in $ext_jsons; do
        [ -f "$ej" ] || continue
        log_info "Patching extensions.json paths: $ej"
        sed -i "s|/files/mozilla/${src_name}|/files/mozilla/${dst_name}|g" "$ej" 2>/dev/null
        sed -i "s|${src_dd}/files/mozilla/${src_name}|${dst_dd}/files/mozilla/${dst_name}|g" "$ej" 2>/dev/null
        sed -i "s|${src_dd}/|${dst_dd}/|g" "$ej" 2>/dev/null
        sed -i "s|${SRC}|${DST}|g" "$ej" 2>/dev/null
    done
    log_ok "extensions.json patched"

    # UUID synchronization. Read prefs.js from the same root as the package
    # source, but always write the UUID map into the target profile prefs.
    log_info "UUID synchronization..."
    local src_prefs="${src_ext_root}/prefs.js"
    [ -f "$src_prefs" ] || src_prefs="${src_profile}/prefs.js"
    local dst_prefs="${dst_profile}/prefs.js"
    if [ -f "$src_prefs" ]; then
        [ ! -f "$dst_prefs" ] && touch "$dst_prefs"
        for pn in "extensions.webextensions.uuids" "extensions.webextensions.ExtensionStorageIDB.enabled" "extensions.enabledScopes" "xpinstall.signatures.required"; do
            local pl=$(grep "\"${pn}\"" "$src_prefs" 2>/dev/null | head -1)
            if [ -n "$pl" ]; then
                local tmp="${dst_prefs}.tmp.$$"
                grep -v "\"${pn}\"" "$dst_prefs" > "$tmp" 2>/dev/null
                mv -f "$tmp" "$dst_prefs" 2>/dev/null
                echo "$pl" >> "$dst_prefs"
                log_ok "Pref: $pn"
            fi
        done
    fi

    # Sideloaded extensions must be allowed to run in the target profile.
    # Firefox defaults autoDisableScopes to 15, which disables add-ons that
    # were placed in the profile by a migration instead of through the UI.
    [ -f "$dst_prefs" ] || touch "$dst_prefs" 2>/dev/null
    if [ -f "$dst_prefs" ]; then
        gecko_put_pref "$dst_prefs" "extensions.autoDisableScopes" "0"
        if ! grep -q '"extensions.enabledScopes"' "$dst_prefs" 2>/dev/null; then
            gecko_put_pref "$dst_prefs" "extensions.enabledScopes" "15"
        fi
        if ! grep -q '"extensions.webextensions.enabledScopes"' "$dst_prefs" 2>/dev/null; then
            gecko_put_pref "$dst_prefs" "extensions.webextensions.enabledScopes" "15"
        fi
        log_ok "Extension scopes enabled"
    fi

    # Firefox keeps a cached add-on startup list beside the manifest. If it
    # survives the merge, the target can start with the old list and report
    # migrated add-ons as missing. Removing it forces a clean XPI rescan.
    rm -f "${dst_profile}/addonStartup.json.lz4" \
        "${dst_files}/addonStartup.json.lz4" 2>/dev/null || true
    log_ok "Add-on startup cache cleared"

    # Extension IndexedDB. Firefox stores extension storage under
    # storage/default on current builds and keeps long-lived data under
    # storage/permanent on some versions.
    local ext_count=0
    for base in default permanent; do
        for sd in "${src_profile}/storage/${base}/moz-extension+++"*; do
            if [ -d "$sd" ]; then
                local dn=$(basename "$sd")
                safe_cp "$sd" "${dst_profile}/storage/${base}/${dn}" "ext-idb: $dn"
                ext_count=$((ext_count + 1))
            fi
        done
        for sd in "${src_files}/storage/${base}/moz-extension+++"*; do
            if [ -d "$sd" ]; then
                local dn=$(basename "$sd")
                safe_cp "$sd" "${dst_files}/storage/${base}/${dn}" "ext-idb (files): $dn"
                safe_cp "$sd" "${dst_profile}/storage/${base}/${dn}" "ext-idb (files to profile): $dn"
                ext_count=$((ext_count + 1))
            fi
        done
    done
    log_ok "Extension stores: $ext_count"

    # Make a failed extension copy visible instead of ending with a silent
    # empty target profile.
    local src_ext_n=0
    local dst_ext_n=0
    if [ -f "${src_ext_root}/extensions.json" ]; then
        src_ext_n=$(tr ',' '\n' < "${src_ext_root}/extensions.json" 2>/dev/null | grep -c '"id"')
    fi
    if [ -f "${dst_ext_root}/extensions.json" ]; then
        dst_ext_n=$(tr ',' '\n' < "${dst_ext_root}/extensions.json" 2>/dev/null | grep -c '"id"')
    fi
    log_info "Extension manifest entries: source=$src_ext_n target=$dst_ext_n"
    if [ "$src_ext_n" -gt 0 ] && [ "$dst_ext_n" -eq 0 ]; then
        log_warn "Source has $src_ext_n extension entries but the target manifest is empty; open Firefox once and check about:addons"
    fi
    else
        log_info "Extension migration disabled; target extensions preserved"
    fi

    # ==== PHASE 5: Firefox Account / Sync ====
    log_info "PHASE 5: FIREFOX ACCOUNT AND SYNC"

    local src_sp="${src_dd}/shared_prefs"
    local dst_sp="${dst_dd}/shared_prefs"
    log_info "Source account files:"
    if [ -d "$src_sp" ]; then
        for f in "$src_sp"/fxa*.xml "$src_sp"/Fxa*.xml "$src_sp"/sync*.xml "$src_sp"/Sync*.xml; do
            [ -f "$f" ] || continue
            log_info "  $(stat -c %s "$f" 2>/dev/null || echo '?') bytes  $(basename "$f")"
        done
    fi
    local account_transferable=0
    local account_written=0
    local src_plain=""
    local src_decrypted=""
    local src_secure=""
    if [ "$MIGRATE_ACCOUNT" = "1" ]; then
        # Nightly keeps the live account in SecureAbove22Preferences. The
        # encrypted value is tied to Nightly's Linux UID, so it cannot simply
        # be copied. Prefer the real Keystore state and unlock it in place.
        for f in "$src_sp/fxaStateAC_kp_post_m.xml" "$src_sp/fxaStateAC.xml"; do
            [ -f "$f" ] || continue
            if grep -q 'name="fxaState"[^>]*>[^<]' "$f" 2>/dev/null; then
                src_secure="$f"
                break
            fi
        done

        if [ -n "$src_secure" ]; then
            local src_uid
            src_uid=$(stat -c '%u' "$src_dd" 2>/dev/null)
            [ -n "$src_uid" ] || src_uid=$(get_uid "$SRC")
            log_info "Nightly Keystore account: $(basename "$src_secure") ($(stat -c %s "$src_secure" 2>/dev/null || echo '?') bytes)"
            local decrypted
            if decrypted=$(gecko_decrypt_firefox_account "$src_secure" "$src_uid" "$SRC"); then
                src_decrypted="$decrypted"
                account_transferable=1
            else
                log_warn "Nightly's Keystore account could not be unlocked; trying a plain-text fallback"
            fi
        fi

        if [ -z "$src_decrypted" ]; then
            # Some builds leave a plain-text copy of the FxA state next to the
            # Keystore store. Its tokens are bound to the source package and
            # are not protected by Android Keystore, so transplanting it both
            # leaks the token into another sandbox and usually fails to sign
            # in anyway. Never copy it; ask the user to sign in on the target.
            for f in "$src_sp/fxaAppState.xml" "$src_sp/fxaStateAC_kp_pre_m.xml"; do
                [ -f "$f" ] || continue
                if grep -q 'name="fxaState"[^>]*>[^<]' "$f" 2>/dev/null; then
                    src_plain="$f"
                    break
                fi
            done
        fi

        if [ -n "$src_decrypted" ]; then
            log_ok "Using the account decrypted from Nightly's Keystore"
        elif [ -n "$src_plain" ]; then
            log_warn "Firefox Account state exists only as unprotected plain text; it was not copied. Sign in on the target to create a Keystore-protected state."
        fi
    fi

    if [ -d "$src_sp" ]; then
        mkdir -p "$dst_sp" 2>/dev/null
        for f in "$src_sp"/*; do
            [ ! -f "$f" ] && continue
            local fname=$(basename "$f")

            # Account state is handled explicitly below. Crypto files are
            # Keystore-bound and must never be transplanted.
            case "$fname" in
                Fxa*|fxa*|SyncAuthInfoCache.xml|syncPrefs.xml|syncEngines.xml|sync.logins.prefs.xml|mozac_feature_accounts_push.xml|*Crypto.xml)
                    continue
                    ;;
                "fenix_preferences.xml")
                    # Fenix keeps pref_key_fxa_signed_in here. Copy it only
                    # when we are also copying a usable account state, so the
                    # target can never claim to be signed in without a state.
                    if [ "$account_transferable" = "1" ]; then
                        safe_cp "$f" "${dst_sp}/${fname}" "shared_pref: $fname"
                    else
                        log_info "Keeping target Fenix settings (no transferable account state)"
                    fi
                    continue
                    ;;
                "${SRC}_preferences.xml")
                    # Older Firefox builds name the settings file after the
                    # package. Rename it only for Firefox-family targets: a
                    # third-party Gecko fork has different settings keys and
                    # would lose setup_complete/profile_ext_* if overwritten.
                    if [ "$account_transferable" = "1" ] && is_firefox_family_target "$DST"; then
                        safe_cp "$f" "${dst_sp}/${DST}_preferences.xml" "settings (renamed)"
                    else
                        log_info "Keeping target settings ($DST)"
                    fi
                    continue
                    ;;
                "${DST}_preferences.xml")
                    # This is the target's own settings file. Preserve it.
                    continue
                    ;;
                *_preferences.xml)
                    # A different Gecko browser's settings file (for example
                    # net.waterfox.android.release_preferences.xml or an old
                    # org.mozilla.firefox_beta_preferences.xml). Copying it
                    # makes the target read another product's namespace and
                    # can reset setup/account/extension state.
                    log_info "Skipping foreign browser settings: $fname"
                    continue
                    ;;
            esac

            safe_cp "$f" "${dst_sp}/${fname}" "shared_pref: $fname"
        done
    fi

    if [ "$MIGRATE_ACCOUNT" != "1" ]; then
        log_info "Firefox Account copy disabled; target account state preserved"
    elif [ "$account_transferable" = "1" ]; then
        # Firefox release/beta use the plain-text shared preference store:
        # fxaAppState.xml contains the serialized FxA state under "fxaState".
        #
        # Remove any leftover secure store from the target. SharedPrefAccountStorage
        # migrates from SecureAbove22Preferences on startup and would otherwise
        # overwrite the state we just copied with the target's old account.
        rm -f "${dst_sp}/fxaStateAC.xml" "${dst_sp}/fxaStatePrefAC.xml" \
              "${dst_sp}/fxaStateAC_kp_post_m.xml" "${dst_sp}/fxaStateAC_kp_pre_m.xml" \
              "${dst_sp}/fxaAppState.xml.bak" "${dst_sp}/fenix_preferences.xml.bak" 2>/dev/null
        if [ -n "$src_decrypted" ]; then
            if cp -f "$src_decrypted" "$dst_sp/fxaAppState.xml"; then
                chmod 600 "$dst_sp/fxaAppState.xml" 2>/dev/null || true
                account_written=1
                log_ok "Firefox Account state unlocked from Nightly Keystore and written"
            else
                log_warn "Decrypted account could not be written to the target"
            fi
            rm -f "$src_decrypted" 2>/dev/null
        else
            log_warn "No Firefox Account state could be written; target account preserved"
        fi
        for n in FxaDeviceSettingsCache.xml SyncAuthInfoCache.xml syncPrefs.xml syncEngines.xml sync.logins.prefs.xml mozac_feature_accounts_push.xml; do
            [ -f "$src_sp/$n" ] && safe_cp "$src_sp/$n" "$dst_sp/$n" "sync pref: $n"
        done
        if [ "$account_written" = "1" ] && \
           grep -q 'name="fxaState"' "$dst_sp/fxaAppState.xml" 2>/dev/null; then
            if [ ! -f "${dst_sp}/fenix_preferences.xml" ]; then
                # A very fresh target may not have created its settings file
                # yet. Without this flag Fenix draws the account card as
                # signed out even though fxaState is present.
                cat > "${dst_sp}/fenix_preferences.xml" <<'PREFEOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="pref_key_fxa_signed_in" value="true" />
</map>
PREFEOF
            else
                gecko_set_pref_bool "${dst_sp}/fenix_preferences.xml" "pref_key_fxa_signed_in" "true"
            fi
            # v1 also copied the package-named settings file. Keep its
            # signed-in flag consistent in case this Firefox build reads it.
            if [ -f "${dst_sp}/${DST}_preferences.xml" ]; then
                gecko_set_pref_bool "${dst_sp}/${DST}_preferences.xml" "pref_key_fxa_signed_in" "true"
            fi
            log_ok "Firefox Account state copied and signed-in flag synchronized"
        else
            # Never claim signed-in without a state. Also leave the target's
            # existing account flag untouched, because a source-side write
            # failure must not sign the target out.
            log_warn "No usable Firefox Account state was written; target account was left as it was"
        fi
        log_info "Target account state was backed up in $BACKUP_DIR/target_shared_prefs"
    elif [ -n "$src_plain" ]; then
        log_warn "Firefox Account state was found only as unprotected plain text and was not copied. Sign in on the target to create a protected state."
    elif [ -n "$src_secure" ] || [ -f "$src_sp/fxaStatePrefAC.xml" ] || \
         [ -f "$src_sp/fxaStateAC_kp_post_m.xml" ] || [ -f "$src_sp/fxaStateAC_kp_pre_m.xml" ]; then
        # SecureAbove22Preferences was present but the bridge could not unlock
        # it. Never copy the encrypted file: it is tied to Nightly's UID and
        # would only produce a broken account card in the target.
        log_warn "Firefox Account is Keystore-protected and was not unlocked; target account preserved. See the Keystore bridge detail above."
    else
        log_info "No Firefox Account state found in source; target account preserved"
    fi

    safe_cp "${src_files}/firefox.settings.services.mozilla.com" "${dst_files}/firefox.settings.services.mozilla.com" "sync settings"
    safe_cp "${src_files}/datastore" "${dst_files}/datastore" "datastore/"
    safe_cp "${src_files}/mozac.feature.recentlyclosed" "${dst_files}/mozac.feature.recentlyclosed" "recently closed"

    prepare_clint_target

    # ==== PHASE 6: Package Name Patching ====
    log_info "PHASE 6: PACKAGE NAME PATCHING"
    if [ -d "$dst_sp" ] && [ "$SRC" != "$DST" ]; then
        for f in "$dst_sp"/*.xml; do
            [ ! -f "$f" ] && continue
            case "$(basename "$f")" in
                fxaAppState.xml|fxaStateAC.xml|fxaStatePrefAC.xml) continue ;;
            esac
            if grep -q "$SRC" "$f" 2>/dev/null; then
                sed -i "s|${SRC}|${DST}|g" "$f" 2>/dev/null
            fi
        done
    fi

    # ==== PHASE 7: Cleanup ====
    log_info "PHASE 7: CLEANUP"
    log_info "Post-copy target files:"
    for n in places.sqlite cookies.sqlite tabs.sqlite prefs.js extensions.json; do
        for d in "$dst_files" "$dst_profile"; do
            if [ -f "${d}/${n}" ]; then
                log_info "  $(stat -c %s "${d}/${n}" 2>/dev/null || echo '?') bytes  ${d}/${n}"
                break
            fi
        done
    done
    verify_sqlite "${G_DST_DB_DIR}/places.sqlite" "places.sqlite"
    verify_sqlite "${dst_profile}/cookies.sqlite" "cookies.sqlite"
    rm -f  "${dst_profile}/addonStartup.json.lz4" 2>/dev/null
    rm -rf "${dst_profile}/startupCache" 2>/dev/null
    rm -f  "${dst_profile}/compatibility.ini" 2>/dev/null

    rm -rf "${dst_dd}/cache" "${dst_dd}/cache2" "${dst_dd}/code_cache" 2>/dev/null

    local uid=$(get_uid "$DST")
    if [ -n "$uid" ]; then
        fix_perms "${dst_dd}/files" "$uid"
        [ -d "${dst_dd}/shared_prefs" ] && fix_perms "${dst_dd}/shared_prefs" "$uid"
    fi

    stop_pkg "$DST"
    log_ok "GECKO MIGRATION COMPLETED! (v9)"
}

if [ -z "$SRC" ] || [ -z "$DST" ]; then
    echo "Usage: $0 <source> <target>" >&2
    exit 1
fi

main
