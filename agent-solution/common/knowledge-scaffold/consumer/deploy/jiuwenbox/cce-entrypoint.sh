#!/bin/sh

set -eu

# JiuwenBox creates nested bubblewrap sandboxes and mounts a private /proc for
# each one. CCE masks the container's inherited /proc mount, so prepare a
# private mount namespace before handing control to the normal entrypoint.
command -v unshare >/dev/null 2>&1 || {
    echo 'CCE JiuwenBox entrypoint requires unshare' >&2
    exit 127
}
command -v mount >/dev/null 2>&1 || {
    echo 'CCE JiuwenBox entrypoint requires mount' >&2
    exit 127
}

exec unshare --mount --propagation private /bin/sh -ec '
    mount -t proc -o nosuid,nodev,noexec proc /proc
    exec /usr/local/bin/onto-jiuwenbox-entrypoint "$@"
' cce-jiuwenbox "$@"
