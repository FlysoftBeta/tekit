#!/bin/sh
set -eu

if [ "$#" -lt 2 ]; then
    echo 'Usage: gen-mitm-cert.sh <name> <dns-name>...' >&2
    exit 2
fi

name=$1
shift
case "$name" in
    ''|*[!a-zA-Z0-9._-]*) echo "Invalid certificate name: $name" >&2; exit 2 ;;
esac

common_name=$1
san=
for dns_name do
    case "$dns_name" in
        \*.*) domain=${dns_name#\*.} ;;
        *) domain=$dns_name ;;
    esac
    case "$domain" in
        ''|*[!a-zA-Z0-9.-]*) echo "Invalid DNS name: $dns_name" >&2; exit 2 ;;
    esac
    san="${san}${san:+,}DNS:$dns_name"
done

repo=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
cert_dir=$repo/android/mitm/src/main/resources/certs
mkdir -p "$cert_dir"
tmp=$(mktemp -d)
trap 'rm -f "$tmp/cert.pem" "$tmp/key.pem" "$tmp/$name.pem"; rmdir "$tmp"' EXIT

MSYS2_ARG_CONV_EXCL='/CN=' openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
    -sha256 -noenc -days 3650 -subj "/CN=$common_name" \
    -addext "subjectAltName=$san" -addext 'basicConstraints=critical,CA:FALSE' \
    -keyout "$tmp/key.pem" -out "$tmp/cert.pem"
{
    tr -d '\015' < "$tmp/cert.pem"
    tr -d '\015' < "$tmp/key.pem"
} > "$tmp/$name.pem"
mv -f "$tmp/$name.pem" "$cert_dir/$name.pem"
