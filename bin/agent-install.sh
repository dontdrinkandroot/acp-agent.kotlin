#!/bin/bash
# Sourced by bin/build-agent and the launch wrapper, never executed directly.
#
# A launch must never rewrite the files the running JVM still loads classes from: the JVM loads
# lazily from lib/*.jar, so a jar replaced under it turns the next still-unloaded class into a
# NoClassDefFoundError naming it in internal form (net/.../AgentSessionImpl$prompt$2$2 for a
# cancelled turn's persist, for example) - cached for that JVM's life, and surfaced to the client
# as an unhelpful internal error. Installing is therefore a separate verb from launching: a build
# installs a NEW release into dist/agent/<label>/ and flips the `current` symlink atomically, while
# the wrapper only resolves, leases and execs. Pruning only ever removes a release that is neither
# current nor leased by a live launcher, so a reinstall cannot break a running session.
#
# Layout: <install root>/{current -> <label>, <label>/{bin,lib}, leases/<label>/<pid>, .lock}
# The lease is taken under the same flock as the flip and prune, so a launcher can never resolve a
# release that a concurrent install prunes before the lease exists.

agent_install_root() { # <repo root>
    printf '%s\n' "$1/dist/agent"
}

# Echoes the directory of the release `current` points at; fails naming the remedy otherwise.
agent_current_release() { # <install root> <program name>
    local install_root=$1 program=$2 label release
    if [ ! -L "$install_root/current" ]; then
        printf '%s\n' "$program: no agent release installed in $install_root - run ./bin/build-agent" >&2
        return 1
    fi
    label=$(readlink "$install_root/current")
    release="$install_root/$label"
    if [ ! -x "$release/bin/acp-agent" ]; then
        printf '%s\n' "$program: installed release '$label' is incomplete in $install_root - run ./bin/build-agent" >&2
        return 1
    fi
    printf '%s\n' "$release"
}

# Resolves the current release and leases it for this process (the PID survives `exec`, and the
# generated start script execs the JVM, so the lease names the JVM). Call before `exec`; the lock
# descriptor is closed again so the released process cannot hold the install lock.
agent_lease_current() { # <install root> <program name> -> echoes the release dir
    local install_root=$1 program=$2 release
    mkdir -p "$install_root"
    exec 9>"$install_root/.lock"
    flock -x 9
    if ! release=$(agent_current_release "$install_root" "$program"); then
        flock -u 9
        exec 9>&-
        return 1
    fi
    mkdir -p "$install_root/leases/$(basename "$release")"
    : >"$install_root/leases/$(basename "$release")/$$"
    flock -u 9
    exec 9>&-
    printf '%s\n' "$release"
}

# Installs <distribution> as a new release and flips `current` atomically. The caller holds the
# lock. Echoes the new release directory.
agent_install_release() { # <install root> <distribution dir> <label prefix>
    local install_root=$1 distribution=$2 label staging suffix=1
    mkdir -p "$install_root/staging"
    staging=$(mktemp -d "$install_root/staging/release.XXXXXX")
    cp -a "$distribution/." "$staging/"
    label=$3
    if [ -e "$install_root/$label" ]; then
        while [ -e "$install_root/$label-$suffix" ]; do
            suffix=$((suffix + 1))
        done
        label="$label-$suffix"
    fi
    mv "$staging" "$install_root/$label"
    # A relative symlink so the install root stays movable; the rename is what makes the flip
    # atomic for a concurrent launcher (it sees the old or the new target, never nothing).
    ln -s "$label" "$install_root/.current.$$"
    mv -T "$install_root/.current.$$" "$install_root/current"
    printf '%s\n' "$install_root/$label"
}

# Removes superseded releases that no live launcher leases, and the dead leases of kept releases.
# The caller holds the lock.
agent_prune_releases() { # <install root>
    local install_root=$1 current entry label lease leases pid leased
    current=$(readlink "$install_root/current" 2>/dev/null) || current=""
    # A copy that died halfway leaves its staging directory behind; it is never a release and
    # nothing can be using it, because installs run under the lock.
    for entry in "$install_root"/staging/*; do
        [ -e "$entry" ] || continue
        rm -rf "$entry"
    done
    for entry in "$install_root"/*/; do
        entry=${entry%/}
        # The glob also matches a symlink to a directory (`current` itself), which is not a release.
        [ -L "$entry" ] && continue
        [ -d "$entry" ] || continue
        label=${entry##*/}
        case $label in
            current | leases | staging) continue ;;
        esac
        leases="$install_root/leases/$label"
        leased=false
        if [ -d "$leases" ]; then
            for lease in "$leases"/*; do
                [ -f "$lease" ] || continue
                pid=${lease##*/}
                if kill -0 "$pid" 2>/dev/null; then
                    leased=true
                else
                    rm -f "$lease"
                fi
            done
            rmdir "$leases" 2>/dev/null || true
        fi
        if [ "$label" = "$current" ] || [ "$leased" = true ]; then
            continue
        fi
        rm -rf "$entry"
    done
}
