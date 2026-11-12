#!/bin/bash
# Puts the TaskView lab server into the SystemUI fork (or takes it out with
# --disable). Run from anywhere inside the checkout. Leaves the changes
# uncommitted; build with ISOLINE_TASKVIEW_LAB=true to also install the client.
#
# Checks run before anything is changed, and a failure halfway rolls back the
# steps already done, so the tree is either fully switched or left as it was.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
top=$(cd "$here/../../../.." && pwd)
fwb="$top/frameworks/base"
rel="packages/SystemUI/src/com/android/systemui/isoline/taskviewlab"
dst="$fwb/$rel"
src="$here/systemui/src"
patch="$here/systemui/systemui-hooks.patch"

die() { echo "enable.sh: $*" >&2; exit 1; }

# Makes directory $2 an exact copy of directory $1 (every file, not only sources:
# files missing in $1 go away).
mirror_dir() {
    local from=$1 to=$2
    rm -rf "$to"
    mkdir -p "$to"
    cp -a "$from"/. "$to"/
}

# Rollback: names of undo functions, run in reverse order by the EXIT trap
# unless the script got to the end.
undo=()
done_ok=false
stage=""

undo_patch_applied() { git -C "$fwb" apply -R "$patch"; }
undo_patch_reversed() { git -C "$fwb" apply "$patch"; }
undo_dst_created() { rm -rf "$dst"; }
undo_src_replaced() { mirror_dir "$stage/saved" "$src"; }
undo_dst_removed() { mirror_dir "$stage/fork" "$dst"; }

on_exit() {
    local i
    if ! $done_ok && [ ${#undo[@]} -gt 0 ]; then
        echo "enable.sh: failed, rolling back" >&2
        for ((i = ${#undo[@]} - 1; i >= 0; i--)); do
            "${undo[i]}" || echo "enable.sh: rollback step failed: ${undo[i]}" >&2
        done
    fi
    if [ -n "$stage" ]; then rm -rf "$stage"; fi
    return 0
}
trap on_exit EXIT

enable() {
    if [ -e "$dst" ] || [ -L "$dst" ]; then
        die "$dst already exists (already enabled?)"
    fi
    git -C "$fwb" apply --check "$patch" ||
        die "the hooks patch does not apply to frameworks/base"
    git -C "$fwb" apply "$patch"
    undo+=(undo_patch_applied)
    undo+=(undo_dst_created)
    mirror_dir "$src" "$dst"
    done_ok=true
    echo "TaskView lab server added to SystemUI ($dst)"
}

disable() {
    if [ ! -d "$dst" ] || [ -L "$dst" ]; then
        die "$dst is not a directory (not enabled?)"
    fi
    git -C "$fwb" apply -R --check "$patch" ||
        die "the hooks patch does not reverse cleanly (hooks edited in the fork?)"
    # Keep edits made in the fork (src/ becomes an exact copy of the fork's directory).
    # Both sets are staged so either side can be restored if a later step fails.
    stage=$(mktemp -d)
    mirror_dir "$dst" "$stage/fork"
    mirror_dir "$src" "$stage/saved"
    git -C "$fwb" apply -R "$patch"
    undo+=(undo_patch_reversed)
    undo+=(undo_src_replaced)
    mirror_dir "$stage/fork" "$src"
    undo+=(undo_dst_removed)
    rm -r "$dst"
    rmdir --ignore-fail-on-non-empty "$(dirname "$dst")"
    done_ok=true
    echo "TaskView lab server removed from SystemUI (sources saved to $src)"
}

case "${1:-}" in
    "") enable ;;
    --disable) disable ;;
    *) echo "usage: $0 [--disable]" >&2; exit 2 ;;
esac
