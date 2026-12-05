# Reading the `matrix` file (sourced by setup.sh and ext/smoke-test.sh).
#   matrix_domains            all domains, in matrix order
#   matrix_configs <domain>   the domain's configurations, macros expanded, row filters kept (config@col=value)
MATRIX_FILE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/matrix"
matrix_domains() { grep -vE '^\s*(#|$)' "$MATRIX_FILE" | awk '{print $1}' | tr '\n' ' '; }
matrix_configs() {
    local t out=""
    # shellcheck disable=SC2046
    for t in $(grep -E "^$1[[:space:]]" "$MATRIX_FILE" | cut -d' ' -f2-); do
        case "$t" in
            LADDER) out="$out alpha-nsonly alpha-dropall alpha-selective alpha-completion alpha-mss" ;;
            ALPHA)  out="$out alpha-rebuilt alpha-nsonly alpha-dropall alpha-selective alpha-completion alpha-mss" ;;
            CLINGO) out="$out clingo-rebuilt clingo-mss" ;;
            OTHERS) out="$out dlv2-rebuilt idlv2 proasp" ;;
            *)      out="$out $t" ;;
        esac
    done
    echo "$out"
}
