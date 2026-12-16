# Runs the commands given as $1, then prints the Terraform outputs as a Kestra output line.
# Sensitive values are redacted here because stdout ends up in logs. Any unexpected JSON layout is dropped.
kestra_print_outputs() {
  set +e
  if [ "$1" -eq 0 ]; then
    kestra_outputs=$(terraform output -json 2>/dev/null | awk '
      state == "" && /^[{][}]$/ { printf "%s", $0; next }
      state == "" && /^[{]$/ { printf "%s", $0; state = "root"; next }
      state == "root" && /^[}]$/ { printf "%s", $0; state = "end"; next }
      state == "root" && /^  "[^"]*": [{]$/ { sub(/[{]$/, ""); printf "%s", $0; safe = 0; state = "output"; next }
      state == "output" && /^    "sensitive": false,$/ { safe = 1; next }
      state == "output" && /^    "value": / {
        sub(/^    "value": /, "")
        printf "%s", safe ? $0 : "\"(sensitive value)\""
        state = safe ? "value" : "redacted"
        next
      }
      (state == "value" || state == "redacted") && /^  [}],?$/ { if (/,$/) printf ","; state = "root"; next }
      state == "value" { printf "%s", $0 }
    ')
    # Leading newline: the last command may not end its line, as `terraform output -raw` does
    [ -z "$kestra_outputs" ] || printf '\n::{"outputs":{"kestraTerraformOutputs":%s}}::\n' "$kestra_outputs"
  fi
  exit "$1"
}
trap 'kestra_print_outputs $?' EXIT
kestra_commands=$1
shift
eval "$kestra_commands"
