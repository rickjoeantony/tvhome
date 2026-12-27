#!/usr/bin/env bash
# Sets TV Home assistant's AI provider from this computer (no typing keys with the remote).
#   tools/assistant-config.sh claude-code          # this machine's ANTHROPIC_BASE_URL + token
#   tools/assistant-config.sh openrouter KEY [MODEL]
#   tools/assistant-config.sh kilo [KEY [MODEL]]    # free models need no key
#   tools/assistant-config.sh opencode [KEY [MODEL]] # free models need no key
#   tools/assistant-config.sh speech [google|groq|deepgram|gemini|sarvam] [KEY [MODEL]]
#   tools/assistant-config.sh voice [system|sarvam] [KEY [VOICE]]
#   tools/assistant-config.sh openai BASE_URL KEY MODEL
#   tools/assistant-config.sh anthropic BASE_URL KEY MODEL [bearer]
#   tools/assistant-config.sh skill add NAME FILE.md [DESCRIPTION] | skill rm NAME | skill ls
set -euo pipefail
export ANDROID_SERIAL="${ANDROID_SERIAL:-192.168.1.2:5555}"
R=dev.tvhome/.AssistantConfigReceiver

q() { printf "'%s'" "${1//\'/\'\\\'\'}"; } # quote for the device shell

send() {
    adb shell "am broadcast -n $R $*" | sed -n 's/.*data="\(.*\)"/\1/p'
}

case "${1:-}" in
    claude-code)
        key="${ANTHROPIC_AUTH_TOKEN:-${ANTHROPIC_API_KEY:-}}"
        bearer=$([ -n "${ANTHROPIC_AUTH_TOKEN:-}" ] && echo true || echo false)
        send --es provider anthropic --es base_url "$(q "${ANTHROPIC_BASE_URL:-https://api.anthropic.com}")" \
            --es api_key "$(q "$key")" --es model "$(q "${ANTHROPIC_MODEL:-claude-sonnet-5-5}")" --ez bearer "$bearer" ;;
    openrouter)
        send --es provider openrouter --es api_key "$(q "$2")" ${3:+--es model "$(q "$3")"} ;;
    kilo)
        send --es provider kilo ${2:+--es api_key "$(q "$2")"} ${3:+--es model "$(q "$3")"} ;;
    opencode)
        send --es provider opencode ${2:+--es api_key "$(q "$2")"} ${3:+--es model "$(q "$3")"} ;;
    speech)
        send --es recognizer "$(q "${2:-google}")" ${3:+--es speech_key "$(q "$3")"} \
            ${4:+--es speech_model "$(q "$4")"} ;;
    voice)
        send --es tts_provider "$(q "${2:-system}")" ${3:+--es sarvam_key "$(q "$3")"} \
            ${4:+--es tts_sarvam_voice "$(q "$4")"} ;;
    openai)
        send --es provider openai --es base_url "$(q "$2")" --es api_key "$(q "$3")" --es model "$(q "$4")" ;;
    anthropic)
        send --es provider anthropic --es base_url "$(q "$2")" --es api_key "$(q "$3")" --es model "$(q "$4")" \
            --ez bearer "$([ "${5:-}" = bearer ] && echo true || echo false)" ;;
    skill)
        case "${2:-}" in
            add) # base64, so any text survives both shells
                [ -f "${4:-}" ] || { sed -n '11p' "$0"; exit 1; }
                send --es skill_name "$(q "$3")" --es skill_body_b64 "$(base64 -w0 "$4")" \
                    ${5:+--es skill_description "$(q "$5")"} ;;
            rm) send --es skill_remove "$(q "${3:?NAME}")" ;;
            ls) send --ez skill_list true ;;
            *) sed -n '11p' "$0"; exit 1 ;;
        esac ;;
    *)
        sed -n '2,11p' "$0"; exit 1 ;;
esac
