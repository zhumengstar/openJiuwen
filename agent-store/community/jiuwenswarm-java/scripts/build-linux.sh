#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd -- "${script_dir}/.." && pwd)
version=0.2.5-SNAPSHOT
distribution_name="jiuwenswarm-java-${version}-linux-x86_64"
distribution_root="${repo_root}/dist/${distribution_name}"
[[ $# == 0 ]] || {
  printf 'Usage: %s\n' "$0" >&2; exit 2;
}
frontend_root="${repo_root}/jiuwenswarm-channel/web/frontend"

java_home_resolved=$("${script_dir}/bootstrap-jdk21-linux.sh" --print-java-home)
export JAVA_HOME=${java_home_resolved}
export JIUWENSWARM_JAVA_HOME=${java_home_resolved}
export PATH="${JAVA_HOME}/bin:${PATH}"

"${script_dir}/doctor-linux.sh"

npm ci --prefix "${repo_root}/scripts"
npm test --prefix "${repo_root}/scripts"
npm ci --prefix "${frontend_root}"
npm run build --prefix "${frontend_root}"
npm run test:java-backend --prefix "${frontend_root}"

"${MAVEN_CMD:-mvn}" -f "${repo_root}/pom.xml" clean verify -Pintegration

rm -rf "${distribution_root}"
mkdir -p "${distribution_root}/lib/node" "${distribution_root}/bin" "${distribution_root}/web"
cp "${repo_root}/jiuwenswarm-server/target/jiuwenswarm-server-${version}-exec.jar" \
  "${distribution_root}/jiuwenswarm-server.jar"
# scripts/ also hosts the Linux shell scripts; ship only the Node project entries.
mkdir -p "${distribution_root}/lib/node/scripts"
rsync -a \
  "${repo_root}/scripts/package.json" \
  "${repo_root}/scripts/package-lock.json" \
  "${repo_root}/scripts/bridge" \
  "${distribution_root}/lib/node/scripts/"
rsync -a "${frontend_root}/dist/" "${distribution_root}/web/"
cp "${script_dir}/doctor-linux.sh" "${script_dir}/setup-runtime-linux.sh" "${distribution_root}/bin/"
cp "${repo_root}/LICENSE" "${repo_root}/README.md" "${distribution_root}/"

tar -C "${repo_root}/dist" -czf "${repo_root}/dist/${distribution_name}.tar.gz" "${distribution_name}"
echo "Linux distribution: ${repo_root}/dist/${distribution_name}.tar.gz"
