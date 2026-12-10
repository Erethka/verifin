#!/bin/bash
# Debian 13. Run from a reviewed, administrator-owned staging directory.
set -euo pipefail
umask 077

if [[ $EUID -ne 0 || $# -ne 1 ]]; then
    echo "Usage: sudo bash install.sh <public-hostname>" >&2
    exit 1
fi
hostname=$1
if [[ ! $hostname =~ ^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$ || $hostname != *.* ]]; then
    echo "A public DNS hostname is required" >&2
    exit 1
fi
exec 9>/run/lock/verifin-sync-deploy.lock
flock -n 9 || { echo "Another deployment is running" >&2; exit 1; }
source_dir=$(cd -- "$(dirname -- "$0")" && pwd)
backup_dir=/root/verifin-sync-backups/$(date -u +%Y%m%dT%H%M%SZ)
install -d -m 700 "$backup_dir"
cp -a /etc/nftables.conf "$backup_dir/nftables.conf"
if [[ -e /etc/nginx/sites-available/verifin-sync || -e /etc/systemd/system/verifin-sync.service ]]; then
    echo "An installation already exists. Review and update it explicitly." >&2
    exit 1
fi
# This firewall layout was checked on the target host before deployment.
grep -q 'table inet host_filter' /etc/nftables.conf
grep -q 'tcp dport { 22, 443, 8443 } ct state new accept' /etc/nftables.conf

rollback() {
    local status=$?
    if (( status == 0 )); then return; fi
    echo "Installation failed at line ${BASH_LINENO[0]} (exit $status)." >&2
    journalctl -u verifin-sync.service -u verifin-sync-backup.service -n 20 --no-pager >&2 || true
    systemctl disable --now verifin-sync.service 2>/dev/null || true
    systemctl disable --now verifin-sync-backup.timer 2>/dev/null || true
    rm -f /etc/nginx/sites-enabled/verifin-sync
    rm -f /etc/nginx/sites-available/verifin-sync /etc/nginx/conf.d/verifin-sync-limits.conf
    rm -f /etc/systemd/system/verifin-sync.service /etc/systemd/system/verifin-sync.service.d/origin.conf
    systemctl daemon-reload
    if nginx -t; then systemctl reload nginx || true; fi
    cp -a "$backup_dir/nftables.conf" /etc/nftables.conf
    while read -r handle; do
        nft delete rule inet host_filter input handle "$handle"
    done < <(nft -a list chain inet host_filter input | awk '/comment "verifin-sync"/ {print $NF}')
    echo "Deployment failed. Dedicated ingress closed; saved configuration: $backup_dir" >&2
}
trap rollback EXIT

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends nginx certbot python3
getent passwd verifin-sync >/dev/null || useradd --system --user-group --home-dir /var/lib/verifin-sync --shell /usr/sbin/nologin verifin-sync
install -d -m 755 -o root -g root /opt/verifin-sync
install -m 644 -o root -g root "$source_dir/server.py" /opt/verifin-sync/server.py
install -m 644 -o root -g root "$source_dir/backup.py" /opt/verifin-sync/backup.py
install -m 644 -o root -g root "$source_dir/verifin-sync.service" /etc/systemd/system/verifin-sync.service
install -m 644 -o root -g root "$source_dir/verifin-sync-backup.service" /etc/systemd/system/verifin-sync-backup.service
install -m 644 -o root -g root "$source_dir/verifin-sync-backup.timer" /etc/systemd/system/verifin-sync-backup.timer
install -d -m 755 /etc/systemd/system/verifin-sync.service.d
printf '[Service]\nEnvironment=VERIFIN_PUBLIC_ORIGIN=https://%s:9443\n' "$hostname" >/etc/systemd/system/verifin-sync.service.d/origin.conf
install -d -m 700 /etc/verifin-sync
for name in write-token read-token; do
    if [[ ! -e /etc/verifin-sync/$name ]]; then
        python3 -c 'import secrets; print(secrets.token_urlsafe(32))' >"/etc/verifin-sync/$name"
    fi
    chmod 600 "/etc/verifin-sync/$name"
done
install -d -m 755 /var/lib/verifin-acme/.well-known/acme-challenge

# Rate and connection limits apply only to the new service.
cat >/etc/nginx/conf.d/verifin-sync-limits.conf <<'EOF'
limit_req_zone $binary_remote_addr zone=verifin_rate:1m rate=2r/s;
limit_conn_zone $server_name zone=verifin_connections:1m;
EOF
cat >>/etc/nginx/conf.d/verifin-sync-limits.conf <<EOF
map \$http_origin \$verifin_origin_allowed {
    default 0;
    "" 1;
    "https://$hostname:9443" 1;
}
EOF
cat >/etc/nginx/sites-available/verifin-sync <<EOF
server {
    listen 80;
    server_name $hostname;
    server_tokens off;
    access_log off;
    error_log /var/log/nginx/verifin-sync-error.log crit;
    client_max_body_size 1k;
    client_header_timeout 10s;
    client_body_timeout 10s;
    keepalive_timeout 5s;
    limit_req zone=verifin_rate burst=30 nodelay;
    limit_req_status 429;
    limit_conn verifin_connections 4;
    limit_conn_status 429;
    if (\$host != "$hostname") { return 421; }
    location /.well-known/acme-challenge/ { root /var/lib/verifin-acme; }
    location / { return 404; }
}
EOF
ln -s /etc/nginx/sites-available/verifin-sync /etc/nginx/sites-enabled/verifin-sync
# Nginx was absent on this host. Remove its newly installed welcome site.
if [[ -L /etc/nginx/sites-enabled/default && $(readlink /etc/nginx/sites-enabled/default) == /etc/nginx/sites-available/default ]]; then
    rm /etc/nginx/sites-enabled/default
fi
nginx -t
systemctl enable --now nginx
systemctl reload nginx

python3 - /etc/nftables.conf <<'PY'
import pathlib, sys
path = pathlib.Path(sys.argv[1])
text = path.read_text()
marker = '        tcp dport { 22, 443, 8443 } ct state new accept'
assert text.count(marker) == 1
path.write_text(text.replace(marker, marker + '\n        tcp dport { 80, 9443 } ct state new accept comment "verifin-sync"'))
PY
nft -c -f /etc/nftables.conf
# Open challenge ingress first. The ledger ingress opens after configuration tests.
nft 'add rule inet host_filter input tcp dport 80 ct state new accept comment "verifin-sync"'
certbot certonly --non-interactive --agree-tos --register-unsafely-without-email \
    --webroot -w /var/lib/verifin-acme -d "$hostname" --cert-name verifin-sync

cat >>/etc/nginx/sites-available/verifin-sync <<EOF
server {
    listen 9443 ssl default_server;
    server_name $hostname;
    ssl_certificate /etc/letsencrypt/live/verifin-sync/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/verifin-sync/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;
    server_tokens off;
    access_log off;
    error_log /var/log/nginx/verifin-sync-error.log crit;
    client_max_body_size 128k;
    client_header_timeout 10s;
    client_body_timeout 10s;
    keepalive_timeout 5s;
    limit_req zone=verifin_rate burst=30 nodelay;
    limit_req_status 429;
    limit_conn verifin_connections 4;
    limit_conn_status 429;
    add_header X-Content-Type-Options nosniff always;
    add_header Cache-Control no-store always;
    if (\$host != "$hostname") { return 421; }
    if (\$verifin_origin_allowed = 0) { return 403; }
    location = /mcp { include /etc/nginx/snippets/verifin-sync-proxy.conf; }
    location = /v1/entries { include /etc/nginx/snippets/verifin-sync-proxy.conf; }
    location = /openapi.json { include /etc/nginx/snippets/verifin-sync-proxy.conf; }
    location / { return 404; }
}
EOF
cat >/etc/nginx/snippets/verifin-sync-proxy.conf <<'EOF'
proxy_pass http://127.0.0.1:18791;
proxy_set_header Host $host;
proxy_set_header Connection close;
proxy_connect_timeout 3s;
proxy_send_timeout 15s;
proxy_read_timeout 20s;
proxy_request_buffering on;
proxy_buffering on;
proxy_max_temp_file_size 0;
proxy_hide_header Server;
EOF
install -d -m 755 /etc/letsencrypt/renewal-hooks/deploy
cat >/etc/letsencrypt/renewal-hooks/deploy/verifin-sync <<'EOF'
#!/bin/sh
set -eu
/usr/sbin/nginx -t
/bin/systemctl reload nginx
EOF
chmod 755 /etc/letsencrypt/renewal-hooks/deploy/verifin-sync
systemctl enable --now certbot.timer
systemd-analyze verify /etc/systemd/system/verifin-sync.service
systemctl daemon-reload
systemctl enable --now verifin-sync.service
systemctl is-active --quiet verifin-sync.service
curl --fail --silent --retry 5 --retry-connrefused --retry-delay 1 --output /dev/null http://127.0.0.1:18791/openapi.json
systemctl start verifin-sync-backup.service
systemctl enable --now verifin-sync-backup.timer
nginx -t
systemctl reload nginx
nft 'add rule inet host_filter input tcp dport 9443 ct state new accept comment "verifin-sync"'

# Hand credentials to the administrator through their private SSH directory.
admin=${SUDO_USER:?Run this installer from the ordinary SSH administrator account}
admin_home=$(getent passwd "$admin" | cut -d: -f6)
handoff=$admin_home/.verifin-setup
install -d -m 700 -o "$admin" -g "$(id -gn "$admin")" "$handoff"
install -m 600 -o "$admin" -g "$(id -gn "$admin")" /etc/verifin-sync/{read-token,write-token} "$handoff/"
printf 'https://%s:9443\n' "$hostname" >"$handoff/server-url"
chown "$admin:$(id -gn "$admin")" "$handoff/server-url"
echo "VeriFin HTTPS service installed. Credential handoff is in $handoff."
