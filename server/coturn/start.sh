#!/bin/sh
# Ждёт сертификат от Caddy, запускает coturn и подхватывает обновлённый сертификат без перезапуска.
set -u
find_cert() { find /caddy/caddy/certificates -name "turn.$DOMAIN.crt" 2>/dev/null | head -1; }
install_cert() {
  crt=$(find_cert); [ -n "$crt" ] || return 1
  mkdir -p /run/turn
  cp "$crt" /run/turn/cert.pem && cp "${crt%.crt}.key" /run/turn/key.pem && chown -R nobody /run/turn && chmod 600 /run/turn/key.pem
}
until install_cert; do echo "жду сертификат turn.$DOMAIN"; sleep 5; done

local_ip=$(hostname -I 2>/dev/null | awk '{print $1}')
external="$PUBLIC_IP"
[ -n "$local_ip" ] && [ "$local_ip" != "$PUBLIC_IP" ] && external="$PUBLIC_IP/$local_ip"

turnserver -n --log-file=stdout --no-cli --fingerprint \
  --use-auth-secret --static-auth-secret="$TURN_SECRET" --realm="turn.$DOMAIN" \
  --listening-port=3478 --tls-listening-port=5349 --min-port=49160 --max-port=49999 \
  --external-ip="$external" --cert=/run/turn/cert.pem --pkey=/run/turn/key.pem \
  --no-multicast-peers --user-quota=40 --total-quota=400 --stale-nonce=600 \
  --allowed-peer-ip="$PUBLIC_IP" ${local_ip:+--allowed-peer-ip="$local_ip"} \
  --denied-peer-ip=0.0.0.0-0.255.255.255 --denied-peer-ip=10.0.0.0-10.255.255.255 \
  --denied-peer-ip=100.64.0.0-100.127.255.255 --denied-peer-ip=127.0.0.0-127.255.255.255 \
  --denied-peer-ip=169.254.0.0-169.254.255.255 --denied-peer-ip=172.16.0.0-172.31.255.255 \
  --denied-peer-ip=192.168.0.0-192.168.255.255 --denied-peer-ip=::1 \
  --denied-peer-ip=fc00::-fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff --denied-peer-ip=fe80::-febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff \
  --proc-user=nobody --proc-group=nogroup &
pid=$!
trap 'kill $pid; wait $pid; exit 0' TERM INT
while kill -0 $pid 2>/dev/null; do
  sleep 3600 & wait $!
  crt=$(find_cert)
  if [ -n "$crt" ] && ! cmp -s "$crt" /run/turn/cert.pem; then install_cert && kill -USR2 $pid; fi
done
