#!/usr/bin/env bash
# Writes hosts.ini from the terraform outputs.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TF="$HERE/../terraform"

ip="$(terraform -chdir="$TF" output -raw host_public_ip)"
user="$(terraform -chdir="$TF" output -raw ssh_user)"

cat > "$HERE/hosts.ini" <<EOF
[bench]
${ip} ansible_user=${user}
EOF

echo "[inventory] wrote $HERE/hosts.ini -> ${user}@${ip}"
