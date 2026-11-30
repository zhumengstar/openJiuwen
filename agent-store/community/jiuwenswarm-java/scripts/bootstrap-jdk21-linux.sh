#!/usr/bin/env bash
set -euo pipefail

runtime_root=${JIUWENSWARM_RUNTIME_DIR:-${JIUWENSWARM_DATA_DIR:-${HOME}/.jiuwenswarm-java}/runtime}
install_root="${runtime_root}/jdk-21"

java_major() {
  "$1/bin/java" -XshowSettings:properties -version 2>&1 \
    | awk -F'= ' '/java.version =/{print $2; exit}' | cut -d. -f1
}

resolve_existing() {
  local candidate
  for candidate in "${JIUWENSWARM_JAVA_HOME:-}" "${JAVA_HOME:-}" \
      "${install_root}" "${HOME}/.jiuwenswarm/runtime/jdk-21" \
      /usr/lib/jvm/java-21-openjdk-amd64; do
    if [[ -n "${candidate}" && -x "${candidate}/bin/java" && -x "${candidate}/bin/javac" ]] \
        && [[ "$(java_major "${candidate}")" == "21" ]]; then
      printf '%s\n' "${candidate}"
      return 0
    fi
  done
  if command -v java >/dev/null 2>&1 && command -v javac >/dev/null 2>&1; then
    candidate=$(dirname -- "$(dirname -- "$(readlink -f "$(command -v java)")")")
    if [[ "$(java_major "${candidate}")" == "21" ]]; then
      printf '%s\n' "${candidate}"
      return 0
    fi
  fi
  return 1
}

if existing_home=$(resolve_existing); then
  printf '%s\n' "${existing_home}"
  exit 0
fi

if [[ "$(uname -s)" != "Linux" || "$(uname -m)" != "x86_64" ]]; then
  echo "JDK bootstrap currently supports Linux x86_64 only" >&2
  exit 1
fi
for command_name in curl jq sha256sum tar; do
  command -v "${command_name}" >/dev/null 2>&1 \
    || { echo "Required command is unavailable: ${command_name}" >&2; exit 1; }
done

asset_api='https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jdk&os=linux&vendor=eclipse'
temporary_root=$(mktemp -d)
cleanup() { rm -rf -- "${temporary_root}"; }
trap cleanup EXIT

curl --fail --location --silent --show-error "${asset_api}" -o "${temporary_root}/assets.json"
package_url=$(jq -er '.[0].binary.package.link' "${temporary_root}/assets.json")
package_sha256=$(jq -er '.[0].binary.package.checksum' "${temporary_root}/assets.json")
curl --fail --location --show-error "${package_url}" -o "${temporary_root}/jdk.tar.gz"
printf '%s  %s\n' "${package_sha256}" "${temporary_root}/jdk.tar.gz" | sha256sum --check --status

mkdir -p "${runtime_root}"
extract_root="${temporary_root}/extract"
mkdir -p "${extract_root}"
tar -xzf "${temporary_root}/jdk.tar.gz" -C "${extract_root}"
downloaded_home=$(find "${extract_root}" -mindepth 1 -maxdepth 1 -type d | head -n 1)
if [[ -z "${downloaded_home}" || "$(java_major "${downloaded_home}")" != "21" ]]; then
  echo "Downloaded archive does not contain a valid JDK 21" >&2
  exit 1
fi
if [[ -e "${install_root}" ]]; then
  echo "Refusing to replace an existing non-JDK-21 path: ${install_root}" >&2
  exit 1
fi
mv -- "${downloaded_home}" "${install_root}"
printf '%s\n' "${install_root}"
