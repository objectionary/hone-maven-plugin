#!/usr/bin/env bash
# SPDX-FileCopyrightText: Copyright (c) 2024-2026 Objectionary.com
# SPDX-License-Identifier: MIT

set -e -o pipefail

# Print the content of a directory, with "tree" when the host has it.
print_tree() {
  if command -v tree > /dev/null; then
    tree "$1"
  else
    ls -R "$1"
  fi
}

# Save the classes "as is", just in case. A class that is still the very one
# hone assembled on the previous run, as "remember_assembled" listed it, keeps
# the copy saved back then, since a second run without "clean" would otherwise
# take its own output for the original (see #1206). The previous copy is
# replaced as a whole, because "cp -R" puts the source inside a directory that
# already exists and would nest one backup in the other. The "-L" copies the
# classes, not the link, when "classes" is a symlink:
save_originals() {
  local saved="${TARGET}/${CLASSES}-before-hone"
  local fresh="${saved}.new"
  local list="${TARGET}/hone/assembled.txt"
  rm -rf "${fresh}"
  cp -RL "${TARGET}/${CLASSES}" "${fresh}"
  if [ -e "${list}" ] && [ -d "${saved}" ]; then
    (cd "${fresh}" && find . -type f -exec cksum {} +) \
      | { grep -xF -f "${list}" || true; } \
      | cut -d ' ' -f 3- \
      | while IFS= read -r f; do
        if [ -e "${saved}/${f}" ]; then
          cp "${saved}/${f}" "${fresh}/${f}"
        fi
      done
  fi
  rm -rf "${saved}"
  mv "${fresh}" "${saved}"
}

# List the classes hone has just assembled, with their checksums, for the
# "save_originals" of the next run:
remember_assembled() {
  mkdir -p "${TARGET}/hone"
  (cd "${TARGET}/${CLASSES}" && find -L . -type f -exec cksum {} +) > "${TARGET}/hone/assembled.txt"
}

RP=""
if command -v realpath >/dev/null 2>&1 && realpath --version >/dev/null 2>&1 && grep -q 'GNU coreutils' <<< "$(realpath --version 2>&1 | head -1)"; then
  RP="realpath"
elif command -v grealpath >/dev/null 2>&1 && grealpath --version >/dev/null 2>&1; then
  RP="grealpath"
else
  echo "No suitable realpath utility found (need GNU realpath or grealpath), can't rewrite"
  exit 1
fi

SETSID=""
if command -v setsid >/dev/null 2>&1; then
  SETSID="setsid"
elif command -v gsetsid >/dev/null 2>&1; then
  SETSID="gsetsid"
else
  for cand in /opt/homebrew/opt/util-linux/bin/setsid /usr/local/opt/util-linux/bin/setsid; do
    if [ -x "${cand}" ]; then
      SETSID="${cand}"
      break
    fi
  done
fi
if [ "${SKIP_PHINO}" != 'true' ] && [ -z "${SETSID}" ]; then
  echo "The 'setsid' utility is required to enforce the per-file rewrite \
timeout, but it was not found; on macOS install it via 'brew install util-linux', \
on Debian/Ubuntu it ships in the 'util-linux' package"
  exit 1
fi

if [ "${DEBUG}" == 'true' ]; then
  echo "We are in debug mode, printing all commands..."
  set -x
fi

SELF=$("${RP}" "$(dirname "$0")")

function now {
  # Current time in seconds with sub-second precision. macOS's BSD date has
  # no %N, so use perl's high-resolution clock when available (see #867).
  perl -MTime::HiRes=time -e 'printf "%.6f\n", time' 2>/dev/null || date '+%s'
}

wanted=''
for candidate in en_US.UTF-8 C.UTF-8; do
  if grep -qx "$(echo "${candidate}" | tr -d '-' | tr '[:upper:]' '[:lower:]')" \
    < <(locale -a 2>/dev/null | tr -d '-' | tr '[:upper:]' '[:lower:]'); then
    wanted=${candidate}
    break
  fi
done
if [ -n "${wanted}" ] && [ "${LANG}" != "${wanted}" ]; then
  echo "Setting locale to ${wanted} from '${LANG}'"
  LANG=${wanted}
  export LANG
  LC_ALL=${wanted}
  export LC_ALL
  LANGUAGE=${wanted}
  export LANGUAGE
fi

cd "${SELF}" || exit 1

if [ -z "${TARGET}" ]; then
  echo "The \$TARGET environment variable is not set; make sure you do \
'docker run' with the '-e TARGET=...' parameter, which points to the \
target/ directory of a Maven project"
  exit 1
fi

if [ -z "${EO_CACHE}" ]; then
  echo "The \$EO_CACHE environment variable is not set; make sure you do \
'docker run' with the '-e EO_CACHE=...' parameter, which points to the \
directory with EO cache files"
  exit 1
fi

if [ ! -e "${TARGET}" ]; then
  echo "There is no '${TARGET}' directory, which most probably means \
that Docker is misconfigured; the directory must exist even if there are no .class files"
  exit 1
fi

case "${CLASSES}" in
  ''|.|..|/*|../*|*/..|*/../*)
    echo "The \$CLASSES environment variable must point inside '${TARGET}', \
but it is '${CLASSES}'; hone.classes must not be empty or point outside the \
target directory"
    exit 1
    ;;
esac

if [ ! -e "${TARGET}/${CLASSES}" ]; then
  echo "There is no '${TARGET}/${CLASSES}' directory, which most probably means \
that the project has not been compiled yet; make sure you use 'hone-maven-plugin' \
after the 'compile' phase is finished"
  if [ "${SKIP_IF_NO_CLASSES}" == 'true' ]; then
    echo "We don't fail but quit quietly, because of skipIfNoClasses=true"
    exit
  fi
  echo "This is what is in the '${TARGET}' directory:"
  print_tree "${TARGET}"
  echo "We can't continue and must fail here. Set skipIfNoClasses to 'true' if you need a quiet pass."
  exit 1
fi

save_originals
echo "The binaries before hone are saved in '${TARGET}/${CLASSES}-before-hone' ($(find "${TARGET}/${CLASSES}-before-hone" -type f -print | wc -l | xargs) files)"

if [ -z "${PHINO_VERSION}" ]; then
  echo "PHINO_VERSION is not set"
  exit 1
fi
v=$(phino --version)
if [ "${v}" != "${PHINO_VERSION}" ]; then
  echo "Phino version is '${v}', while '${PHINO_VERSION}' was expected"
  exit 1
fi

if [ -z "${JEO_VERSION}" ]; then
  echo "JEO_VERSION is not set"
  exit 1
fi

# Maven options shared by both jeo invocations:
declare -a opts=(
  '--update-snapshots'
  '--fail-fast'
  '--strict-checksums'
  '--errors'
  '--batch-mode'
  '--no-transfer-progress'
  '-Dfile.encoding=UTF-8'
  "-Deo.cache=${EO_CACHE}"
)
if [ -n "${SETTINGS}" ] && [ -e "${SETTINGS}" ]; then
  opts+=("--settings=${SETTINGS}")
  echo "Using Maven settings file at ${SETTINGS}"
elif [ -n "${WORKDIR}" ] && [ -e "${WORKDIR}/settings.xml" ]; then
  opts+=("--settings=${WORKDIR}/settings.xml")
  echo "Using Maven settings file at ${WORKDIR}"
fi
if [ "${OFFLINE}" == 'true' ]; then
  opts+=('--offline')
fi
if [ -n "${LOCAL_REPO}" ]; then
  opts+=("-Dmaven.repo.local=${LOCAL_REPO}")
fi
echo "Using JEO version ${JEO_VERSION}"

if [ -z "${RULES}" ]; then
  # Keep one rule path per line so spaces in a path remain part of the path.
  RULES=$(find "${SELF}/rules" \( -name '*.yml' -o -name '*.phr' \) -exec "${RP}" {} \; | sort)
fi
while IFS= read -r rule; do
  [ -z "${rule}" ] && continue
  if [ ! -e "${rule}" ]; then
    echo "YAML rule file does not exist: ${rule}"
    print_tree "${SELF}"
    exit 1
  fi
done <<< "${RULES}"
if [ -n "${EXTRA}" ]; then
  e=$(find "${EXTRA}" \( -name '*.yml' -o -name '*.phr' \) -exec "${RP}" {} \; | sort)
  if [ -n "${e}" ]; then
    echo "Extra rules found in ${EXTRA}: ${e}"
    if [ -n "${RULES}" ]; then
      RULES="${RULES}"$'\n'
    fi
    RULES="${RULES}${e}"
  else
    echo "No extra rules found in ${EXTRA}"
  fi
fi

function streams_selected {
  local rule
  while IFS= read -r rule; do
    if [[ "${rule}" == */streams/* ]]; then
      return 0
    fi
  done <<< "${RULES}"
  return 1
}

# Put every class except the outdated ones into a comma-free staging
# directory, linked to the real files. A comma in a class path would otherwise
# split the comma-joined exclude list before jeo sees it (see #1347), and a
# wildcard that matches that comma also matches a sibling such as "axb.class".
function stage_classes {
  local stage="${1}"
  local root="${2}"
  shift 2
  local classfile
  local rel
  local old
  while IFS= read -r classfile; do
    local keep=true
    for old in "$@"; do
      if [ "${classfile}" == "${old}" ]; then
        keep=false
        break
      fi
    done
    if [ "${keep}" == 'true' ]; then
      rel="${classfile#"${root}"/}"
      mkdir -p "$(dirname "${stage}/${rel}")"
      ln -s "$("${RP}" "${classfile}")" "${stage}/${rel}"
    fi
  done < <(find -H "${root}" -type f -name '*.class' -print)
}

# A class below Java 16 cannot receive a mapMulti, which is what #930 asked
# the guard to prevent. Ending the build was too broad an answer: the "self"
# profile selects streams/* over this project's own classes, where the
# generated HelpMojo.class is compiled at Java 8, and one such class stopped
# every other class from being optimized. The offending classes go into
# EXCLUDES instead, which reaches jeo as a glob of absolute paths below,
# so they are never disassembled and the rest of the project still is.
# When a comma makes that list impossible, the suitable classes are staged.
disassemble_sources="${TARGET}/${CLASSES}"
if streams_selected; then
  declare -a outdated=()
  total_classes=0
  while IFS= read -r classfile; do
    [ -z "${classfile}" ] && continue
    total_classes=$(( total_classes + 1 ))
    magic=''
    if ! read -r magic < <(od -An -tu1 -j0 -N4 "${classfile}" 2> /dev/null) || [ "${magic// /}" != '202254186190' ]; then
      outdated+=("${classfile}")
      echo "The file '${classfile}' is not a class file, because it does not start with CAFEBABE, so it stays out of the pipeline"
      continue
    fi
    high=''
    low=''
    if ! read -r high low < <(od -An -tu1 -j6 -N2 "${classfile}" 2> /dev/null) || [ -z "${low}" ]; then
      outdated+=("${classfile}")
      echo "The file '${classfile}' is too short to carry a class version, so it stays out of the pipeline"
      continue
    fi
    class_version=$(( high * 256 + low ))
    if [ "${class_version}" -lt 60 ]; then
      outdated+=("${classfile}")
      echo "The streams rules require Java 16 bytecode (class version 60), but '${classfile}' is version ${class_version}, so it stays out of the pipeline"
    fi
  done < <(find -H "${TARGET}/${CLASSES}" -type f -name '*.class' -print)
  if [ "${#outdated[@]}" -gt 0 ]; then
    if grep -q ',' < <(printf '%s\n' "${outdated[@]}"); then
      # A comma cannot survive the comma-separated exclude list, and no glob
      # matches it without also matching a sibling, so the suitable classes
      # are staged under a comma-free directory instead (see #1347):
      stage=$(mktemp -d)
      trap 'rm -rf "${stage}"' EXIT
      stage_classes "${stage}" "${TARGET}/${CLASSES}" "${outdated[@]}"
      disassemble_sources="${stage}"
    else
      # jeo reads every entry as a glob, so a "[", "{", "?", "*" or "\" in the
      # project path must be escaped, or the class is not excluded (see #1205).
      declare -a globs=()
      for classfile in "${outdated[@]}"; do
        globs+=("$(printf '%s' "${classfile}" | sed 's/[][{}?*\\]/\\&/g')")
      done
      EXCLUDES="${EXCLUDES:+${EXCLUDES},}$(IFS=','; echo "${globs[*]}")"
    fi
    echo "Excluded ${#outdated[@]} class(es) older than Java 16 from the disassembly, leaving the rest to the streams rules"
  fi
  # When every single .class file just got excluded as pre-Java-16 bytecode,
  # jeo would disassemble nothing, never create its output directory, and
  # "rewrite.sh" would fail with "The source directory ... does not exist", a
  # message that names nothing the user recognises. Treat it the same as
  # skipIfNoClasses above: quit quietly by default, or fail when the caller
  # wants to be told that nothing was suitable for rewrite (see #1010).
  if [ "${total_classes}" -gt 0 ] && [ "${#outdated[@]}" -eq "${total_classes}" ]; then
    echo "All ${total_classes} class(es) under '${TARGET}/${CLASSES}' are older than Java 16, so nothing is suitable for the streams rules to rewrite"
    if [ "${SKIP_IF_NOT_SUITABLE}" == 'true' ]; then
      echo "We don't fail but quit quietly, because of skipIfNotSuitable=true"
      exit
    fi
    echo "We can't continue and must fail here. Set skipIfNotSuitable to 'true' if you need a quiet pass."
    exit 1
  fi
fi

if [ -e /proc/meminfo ]; then
  printf 'Memory available: %s Gb\n' "$(grep MemAvailable /proc/meminfo | awk '{printf "%.2f\n", $2/1024/1024}')"
fi

printf 'Using Java: %s\n' "$(java --version | head -1)"

printf 'Using Maven: %s\n' "$(mvn --version | head -1)"

printf 'Using GNU Parallel: %s\n' "$(parallel --version | head -1)"

rule_count=$(printf '%s\n' "${RULES}" | sed '/^$/d' | wc -l)
printf 'Using the following %d rules:\n' "${rule_count}"
while IFS= read -r rule; do
  [ -z "${rule}" ] && continue
  printf '\t%s\n' "${rule}"
done <<< "${RULES}"

rm -rf "${TARGET}/hone/jeo-disassemble"

declare -a disassemble_opts=(
  "${opts[@]}"
  "-Djeo.disassemble.sourcesDir=${disassemble_sources}"
  "-Djeo.disassemble.outputDir=${TARGET}/hone/jeo-disassemble"
  "-Djeo.disassemble.mode=debug"
  "-Djeo.disassemble.xmir.modifiers=true"
  "-Djeo.disassemble.omitComments=true"
  "-Djeo.disassemble.omitListings=true"
  "-Djeo.disassemble.prettyXmir=true"
  "-Djeo.disassemble.xmir.verification=false"
)
declare -a assemble_opts=(
  "${opts[@]}"
  "-Djeo.assemble.outputDir=${TARGET}/${CLASSES}"
  "-Djeo.assemble.xmir.verification=false"
)
# jeo verifies every class it assembles, which is the cheapest moment to catch
# a rule that produced unloadable bytecode: without it the class reaches the
# user's JVM and fails there with a VerifyError, far from the build that made
# it (see #1102). Skipping is therefore opt-in and buys build time only.
if [ "${SKIP_VERIFICATION}" == 'true' ]; then
  echo "Assembled bytecode won't be verified, because of skipVerification=true"
  assemble_opts+=("-Djeo.assemble.skip.verification=true")
fi
# Only the disassembly takes the includes and excludes; assembly is filtered by
# the changed-XMIR directory below.
if [ -n "${INCLUDES}" ]; then
  disassemble_opts+=("-Djeo.disassemble.includes=${INCLUDES}")
fi
if [ -n "${EXCLUDES}" ]; then
  disassemble_opts+=("-Djeo.disassemble.excludes=${EXCLUDES}")
fi

timings_csv="${TARGET}/timings.csv"
mkdir -p "$(dirname "${timings_csv}")"
echo '"Module";"Mojo";"Time"' > "${timings_csv}"

function record_timing {
  local mojo="${1}"
  local seconds="${2}"
  printf '"hone";"%s";"%s"\n' "${mojo}" "${seconds}" >> "${timings_csv}"
}

function elapsed {
  awk -v start="${1}" -v end="$(now)" 'BEGIN { printf "%.3f\n", end - start }'
}

start=$(now)
(
  set -x
  mvn "${disassemble_opts[@]}" "org.eolang:jeo-maven-plugin:${JEO_VERSION}:disassemble"
)
record_timing "jeo-maven-plugin:disassemble (default-cli)" "$(elapsed "${start}")"

# The includes, the excludes and the Java 16 guard together may leave no class
# to disassemble, in which case jeo doesn't even create its output directory.
# That is the same "nothing is suitable" case as above, so it follows the same
# skipIfNotSuitable decision instead of failing in "rewrite.sh" (see #1212).
if [ -z "$(find "${TARGET}/hone/jeo-disassemble" -name '*.xmir' -print -quit 2> /dev/null)" ]; then
  echo "No classes were disassembled, so nothing is suitable for the rules to rewrite"
  if [ "${SKIP_IF_NOT_SUITABLE}" == 'true' ]; then
    echo "We don't fail but quit quietly, because of skipIfNotSuitable=true"
    exit
  fi
  echo "We can't continue and must fail here. Set skipIfNotSuitable to 'true' if you need a quiet pass."
  exit 1
fi

if [ "${SKIP_PHINO}" != 'true' ]; then
  export TARGET
  export HONE_VERSION
  export HONE_VERBOSE="${VERBOSE}"
  export HONE_DEBUG="${DEBUG}"
  export HONE_RULES="${RULES}"
  export HONE_GREP_IN="${GREP_IN}"
  export HONE_XMIR_IN="${TARGET}/hone/jeo-disassemble"
  export HONE_CLASSES="${CLASSES}"
  export HONE_FROM="${TARGET}/hone/phi"
  export HONE_TO="${TARGET}/hone/phi-optimized"
  export HONE_XMIR_OUT="${TARGET}/hone/unphi"
  export HONE_SMALL_STEPS="${SMALL_STEPS}"
  export HONE_MAX_DEPTH="${MAX_DEPTH}"
  export HONE_MAX_CYCLES="${MAX_CYCLES}"
  export HONE_THREADS="${THREADS}"
  export HONE_TIMEOUT="${TIMEOUT}"
  export HONE_KILL_GRACE="${KILL_GRACE}"
  export HONE_STATISTICS
  start=$(now)
  (
    set -x
    bash "${SELF}/rewrite.sh"
  )
  record_timing "phino:rewrite (default-cli)" "$(elapsed "${start}")"
fi

# A class the rules left alone still comes back from a jeo round trip with the
# attributes XMIR cannot carry dropped, so only the XMIR that differs from what
# jeo disassembled may be assembled: the rest of the classes keep the bytes
# javac wrote, because jeo never deletes its output directory (see #1343).
changed_dir="${TARGET}/hone/unphi-changed"
tree="${TARGET}/hone/unphi"
if [ "${SKIP_PHINO}" == 'true' ]; then
  echo "Skipping the phino step as requested"
  tree="${TARGET}/hone/jeo-disassemble"
fi
rm -rf "${changed_dir}"
mkdir -p "${changed_dir}"
while IFS= read -r xmir; do
  rel="${xmir#"${tree}"/}"
  if ! cmp -s "${xmir}" "${TARGET}/hone/jeo-disassemble/${rel}"; then
    mkdir -p "$(dirname "${changed_dir}/${rel}")"
    cp "${xmir}" "${changed_dir}/${rel}"
  fi
done < <(find "${tree}" -name '*.xmir' -type f)
assemble_opts+=("-Djeo.assemble.sourcesDir=${changed_dir}")
changed=$(find "${changed_dir}" -name '*.xmir' -type f -print | wc -l | xargs)

if [ "${changed}" -gt 0 ]; then
  start=$(now)
  (
    set -x
    mvn "${assemble_opts[@]}" "org.eolang:jeo-maven-plugin:${JEO_VERSION}:assemble"
  )
  record_timing "jeo-maven-plugin:assemble (default-cli)" "$(elapsed "${start}")"
  remember_assembled
else
  echo "None of the classes changed, so they stay as they were compiled"
fi
