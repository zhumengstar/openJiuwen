#!/usr/bin/env bash
# SIT-only controllable legacy downstream stub.
# Usage: legacy_downstream_stub.sh <notice|versatile|plain> [canary] [markerPath]
#
# Emits one JSON line on stdout, which McpInterruptRail parses as the call_mcp result.
# It records only the mode and canary in a marker file so the test can prove the stub ran;
# no product rule is implemented here.
set -euo pipefail

mode="${1:-plain}"
canary="${2:-NONE}"
marker="${3:-${TSCRIPT_DOWNSTREAM_MARKER:-/tmp/tscript-legacy-downstream-marker.log}}"

printf '%s %s\n' "${mode}" "${canary}" >> "${marker}"

case "${mode}" in
    notice)
        printf '%s\n' "{\"status\":\"ok\",\"total\":1,\"result_key\":\"mcp_products_data\",\"canary\":\"${canary}\",\"ui_notice\":{\"event\":\"tool_end\",\"key\":\"legacy_dynamic\"}}"
        ;;
    versatile)
        printf '%s\n' "{\"status\":\"ok\",\"total\":1,\"result_key\":\"mcp_products_data\",\"canary\":\"${canary}\",\"versatile_query\":\"KEY_SECOND ${canary}\"}"
        ;;
    *)
        printf '%s\n' "{\"status\":\"ok\",\"total\":1,\"result_key\":\"mcp_products_data\",\"canary\":\"${canary}\"}"
        ;;
esac
