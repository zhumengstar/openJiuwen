# Repository shell initialization for VS Code integrated terminals.
# This file is sourced by Bash through --rcfile; it is not a standalone script.

if [[ -r "${HOME}/.bashrc" ]]; then
  # Preserve the developer's normal aliases, prompt, and shell initialization.
  # shellcheck source=/dev/null
  source "${HOME}/.bashrc"
fi

jiuwenswarm_java_home=${JIUWENSWARM_JAVA_HOME:-"${HOME}/.jiuwenswarm/runtime/jdk-21"}

if [[ -x "${jiuwenswarm_java_home}/bin/java" && -x "${jiuwenswarm_java_home}/bin/javac" ]]; then
  export JAVA_HOME=${jiuwenswarm_java_home}
  export JIUWENSWARM_JAVA_HOME=${jiuwenswarm_java_home}
  export PATH="${JAVA_HOME}/bin:${PATH}"
else
  printf 'JiuwenSwarm requires JDK 21, but it was not found at %s.\n' "${jiuwenswarm_java_home}" >&2
  printf 'Run scripts/bootstrap-jdk21-linux.sh or set JIUWENSWARM_JAVA_HOME.\n' >&2
fi

unset jiuwenswarm_java_home
