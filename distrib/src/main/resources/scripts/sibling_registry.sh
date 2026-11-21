#!/bin/bash
# Copyright (c) 2026 YOFC IOT and others
# SPDX-License-Identifier: EPL-2.0

# Package metadata only: never change keys, snapshots, leases or runtime .data.
# The postrm embeds this function because dpkg removes package payloads first.
update_sibling_registry() (
    local action=$1 sibling=$2 base=$3 home=$4 framework registry parent mode owner lock tmp rc
    local registry_mode=644 registry_group=0
    [ "${base}" = /opt/eclipse ] && [ "${home}" = kura ] || return 1
    [[ "${sibling}" =~ ^[a-z][a-z0-9-]*$ ]] || return 1
    [ "${action}" = install ] || [ "${action}" = remove ] || [ "${action}" = check ] || return 1
    framework="${base}/${home}/framework"
    if [ ! -e "${framework}" ] && [ ! -L "${framework}" ] && [ "${action}" = remove ]; then
        return 0
    fi
    [ -d "${framework}" ] && [ ! -L "${framework}" ] || return 1
    # Permit the Core-owned kura symlink; all canonical ancestors must be safe.
    local public_framework=${framework}
    cd -P -- "${public_framework}" || return 1
    framework=.
    registry="${framework}/sibling-install-order"
    parent=$(pwd -P) || return 1
    while :; do
        [ -d "${parent}" ] && [ ! -L "${parent}" ] && [ "$(stat -c '%u' -- "${parent}")" = 0 ] || return 1
        mode=$(stat -c '%a' -- "${parent}") || return 1
        (( (8#${mode} & 8#022) == 0 )) || return 1
        [ "${parent}" != / ] || break
        parent=$(dirname -- "${parent}")
    done
    lock="${framework}/sibling-install-order.lock"
    if [ ! -e "${lock}" ] && [ ! -L "${lock}" ]; then
        (umask 077; set -o noclobber; : > "${lock}") 2>/dev/null || [ -e "${lock}" ] || return 1
    fi
    [ -f "${lock}" ] && [ ! -L "${lock}" ] && [ "$(stat -c '%u:%h' -- "${lock}")" = 0:1 ] || return 1
    mode=$(stat -c '%a' -- "${lock}") || return 1
    (( (8#${mode} & 8#022) == 0 )) || return 1
    # Open read-only, without truncating or changing any pre-existing inode.
    exec 9< "${lock}" || return 1
    flock -x -w 30 9 || return 1
    # A waiter may have opened the retired generation's lock before Core switched homes.
    [[ . -ef "${public_framework}" && ! -L "${public_framework}" &&
        "${lock}" -ef /dev/fd/9 && ! -L "${lock}" ]] || return 1
    [ ! -L "${registry}" ] || return 1
    if [ -e "${registry}" ]; then
        [ -f "${registry}" ] && [ "$(stat -c '%h' -- "${registry}")" = 1 ] || return 1
        owner=$(stat -c '%u' -- "${registry}") || return 1
        [ "${owner}" = 0 ] || [ "${owner}" = "$(id -u kurad)" ] || return 1
        if [ "${owner}" = 0 ]; then
            registry_mode=$(stat -c '%a' -- "${registry}") || return 1
            registry_group=$(stat -c '%g' -- "${registry}") || return 1
            (( (8#${registry_mode} & 8#7022) == 0 )) || return 1
        fi
    elif [ "${action}" = remove ]; then
        return 0
    fi
    if [ "${action}" = check ]; then
        return 0
    fi
    tmp=$(mktemp "${framework}/.sibling-install-order.XXXXXX") || return 1
    trap 'rm -f -- "${tmp}"' EXIT
    # Never chown/chmod a legacy application-owned inode; replace only the
    # registry entry in its protected directory, preserving other hardlinks.
    if [ -f "${registry}" ]; then
        if [ "${action}" = remove ]; then
            # Debian sed preserves the final newline status of every retained line.
            LC_ALL=C sed "/^${sibling}$/d" "${registry}" > "${tmp}" || return 1
        else
            cat -- "${registry}" > "${tmp}" || return 1
        fi
    fi
    if [ "${action}" = install ]; then
        if grep -qFx -- "${sibling}" "${tmp}"; then
            :
        else
            rc=$?
            [ "${rc}" = 1 ] || return 1
            if [ -s "${tmp}" ] && [ -n "$(tail -c 1 -- "${tmp}")" ]; then
                printf '\n' >> "${tmp}" || return 1
            fi
            printf '%s\n' "${sibling}" >> "${tmp}" || return 1
        fi
    fi
    if [ "${owner:-}" = 0 ]; then
        if cmp -s -- "${registry}" "${tmp}"; then
            return 0
        else
            [ "$?" = 1 ] || return 1
        fi
    fi
    chown "0:${registry_group}" "${tmp}" || return 1
    if [ "${owner:-}" = 0 ]; then
        # Mode bits alone cannot reproduce a site's POSIX ACL entries.
        cp --attributes-only --preserve=mode -- "${registry}" "${tmp}" || return 1
    else
        chmod 644 "${tmp}" || return 1
    fi
    mv -fT -- "${tmp}" "${registry}"
)
