#!/usr/bin/env bash
# Sets up TV Home's IPTV sources and TV provider sign-ins from this computer.
#   tools/iptv-config.sh add-m3u NAME URL [OPTIONS]
#   tools/iptv-config.sh add-xtream NAME SERVER USER PASS [OPTIONS]
#   tools/iptv-config.sh add-stalker NAME PORTAL MAC [--login USER PASS] [OPTIONS]
#   tools/iptv-config.sh set ID FIELD VALUE   # ID or name; FIELD: name url username password mac serial
#       device_id device_id2 signature ua user_agent referer origin headers epg_url player enabled live_only
#       derive_ids adult languages
#   tools/iptv-config.sh rm ID | ls | refresh [ID] | uas
#   tools/iptv-config.sh providers | provider-login NAME ACCOUNT PASSWORD | provider-otp NAME ACCOUNT [CODE]
#   tools/iptv-config.sh provider-verify NAME [ACCOUNT] CODE | provider-logout NAME
#   tools/iptv-config.sh provider-session NAME ACCOUNT   (JSON session map on stdin, e.g. API-key sign-in)
#   tools/iptv-config.sh sunnxt-login ACCOUNT PASSWORD | sunnxt-logout   (same as provider-* NAME=SunNXT)
# OPTIONS: --ua TEMPLATE (uas lists them) or --ua-custom STRING, --referer URL, --origin URL,
#   --header 'Name: value' (repeat it), --epg URL, --player auto|builtin|vlc|kodi, --all (keep films
#   and series), --off (add it turned off); Stalker: --serial S --device-id ID --device-id2 ID --signature S
set -euo pipefail
export ANDROID_SERIAL="${ANDROID_SERIAL:-192.168.1.2:5555}"
R=dev.tvhome/.IptvConfigReceiver

usage() { sed -n '2,16p' "$0"; exit 1; }

# The session JSON from stdin; typed at a terminal it isn't echoed, since it holds tokens.
session_json() {
    if [ -t 0 ]; then
        echo "Paste the session JSON, then press Ctrl-D (it is not shown):" >&2
        trap 'stty echo' EXIT
        stty -echo
        cat
        stty echo
        trap - EXIT
        echo >&2
    else
        cat
    fi
}

# Values travel as FIELD_b64, so &, |, ? and quotes in URLs and passwords survive both shells.
args=()
field() {
    if [ -n "$2" ]; then
        args+=(--es "$1_b64" "$(printf '%s' "$2" | base64 -w0)")
    else
        args+=(--es "$1" "''") # empty clears the field
    fi
}

options() {
    local headers=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --ua) field ua "${2:?--ua TEMPLATE}"; shift 2 ;;
            --ua-custom) field user_agent "${2:?--ua-custom STRING}"; shift 2 ;;
            --referer) field referer "${2:?--referer URL}"; shift 2 ;;
            --origin) field origin "${2:?--origin URL}"; shift 2 ;;
            --header) headers+="${headers:+$'\n'}${2:?--header 'Name: value'}"; shift 2 ;;
            --epg) field epg_url "${2:?--epg URL}"; shift 2 ;;
            --player) field player "${2:?--player auto|builtin|vlc|kodi}"; shift 2 ;;
            --login) field username "${2:?--login USER PASS}"; field password "${3:?--login USER PASS}"; shift 3 ;;
            --serial) field serial "${2:?}"; shift 2 ;;
            --device-id) field device_id "${2:?}"; shift 2 ;;
            --device-id2) field device_id2 "${2:?}"; shift 2 ;;
            --signature) field signature "${2:?}"; shift 2 ;;
            --all) field live_only false; shift ;;
            --off) field enabled false; shift ;;
            *) echo "unknown option $1" >&2; usage ;;
        esac
    done
    [ -z "$headers" ] || field headers "$headers"
}

# Prints the receiver's answer, which may run over several lines.
send() {
    local out
    out=$(adb shell "am broadcast -n $R $*" | tr -d '\r')
    case "$out" in
        *'data="'*) out=${out#*data=\"}; printf '%s\n' "${out%\"}" ;;
        *) printf '%s\n' "$out" >&2; echo "No answer: is TV Home 2.22 installed?" >&2; exit 1 ;;
    esac
}

case "${1:-}" in
    add-m3u)
        [ $# -ge 3 ] || usage
        field type m3u; field name "$2"; field url "$3"; shift 3; options "$@"
        send --es op add "${args[@]}" ;;
    add-xtream)
        [ $# -ge 5 ] || usage
        field type xtream; field name "$2"; field url "$3"; field username "$4"; field password "$5"; shift 5
        options "$@"
        send --es op add "${args[@]}" ;;
    add-stalker)
        [ $# -ge 4 ] || usage
        field type stalker; field name "$2"; field url "$3"; field mac "$4"; shift 4; options "$@"
        send --es op add "${args[@]}" ;;
    set)
        [ $# -eq 4 ] && [[ "$3" =~ ^[a-z0-9_]+$ ]] || usage
        field id "$2"; field "$3" "$4"
        send --es op update "${args[@]}" ;;
    rm)
        field id "${2:?rm ID}"; send --es op remove "${args[@]}" ;;
    ls)
        send --es op list ;;
    refresh)
        [ -z "${2:-}" ] || field id "$2"
        send --es op refresh ${args[@]+"${args[@]}"} ;;
    uas)
        send --es op uas ;;
    providers)
        send --es op providers ;;
    provider-login)
        [ $# -ge 4 ] || usage
        field provider "$2"; field account "$3"; field password "$4"
        send --es op provider-login "${args[@]}" ;;
    provider-otp)
        [ $# -ge 3 ] || usage
        field provider "$2"; field account "$3"
        [ -z "${4:-}" ] || field code "$4"
        send --es op provider-otp "${args[@]}" ;;
    provider-verify)
        [ $# -ge 3 ] || usage
        field provider "$2"
        if [ $# -ge 4 ]; then field account "$3"; field code "$4"; else field code "$3"; fi
        send --es op provider-verify "${args[@]}" ;;
    provider-logout)
        field provider "${2:?provider-logout NAME}"
        send --es op provider-logout "${args[@]}" ;;
    provider-session)
        [ $# -eq 3 ] || usage
        field provider "$2"; field account "$3"; field session "$(session_json)"
        send --es op provider-session "${args[@]}" ;;
    sunnxt-login)
        [ $# -ge 3 ] || usage
        field account "$2"; field password "$3"
        send --es op sunnxt-login "${args[@]}" ;;
    sunnxt-logout)
        send --es op sunnxt-logout ;;
    *)
        usage ;;
esac
