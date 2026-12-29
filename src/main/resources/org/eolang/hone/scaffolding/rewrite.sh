#!/usr/bin/env bash
# SPDX-FileCopyrightText: Copyright (c) 2024-2026 Objectionary.com
# SPDX-License-Identifier: MIT

set -e -o pipefail

RP=""
if command -v realpath >/dev/null 2>&1 && realpath --version >/dev/null 2>&1 && grep -q 'GNU coreutils' <<< "$(realpath --version 2>&1 | head -1)"; then
  RP="realpath"
elif command -v grealpath >/dev/null 2>&1 && grealpath --version >/dev/null 2>&1; then
  RP="grealpath"
else
  echo "No suitable realpath utility found (need GNU realpath or grealpath), can't rewrite"
  exit 1
fi

if ! "${RP}" --version >/dev/null; then
  echo "The system doesn't have GNU Coreutils installed, can't rewrite"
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

# The name carries CLASSES, so a second execution of the same module for
# another directory, like test-classes, keeps its own rows (see #1344). A
# nested directory is flattened, because hone:summary scans one level deep:
statistics_csv="${TARGET}/hone-statistics-$(printf '%s' "${CLASSES:-classes}" | tr "/" "-" | tr "\\\\" "-").csv"

function verbose {
  if [ "${HONE_VERBOSE}" == 'true' ]; then
    echo "$@"
  fi
}

# Whether the verbose messages are printed at all. A message whose text costs
# a "du" or a "diff" must be built inside this test, because the shell expands
# every substitution in the arguments of "verbose" before the function is
# entered, and a thrown away message then costs six forks per class (see #1041).
function verbosely {
  [ "${HONE_VERBOSE}" == 'true' ]
}

function statistics_header {
  if [ "${HONE_STATISTICS}" == 'true' ]; then
    local csv="${1}"
    echo "ID,Before,After,Changed,LinesPerSec" > "${csv}"
  fi
}

function statistics_row {
  if [ "${HONE_STATISTICS}" == 'true' ]; then
    local csv="${1}"
    local idx="${2}"
    local phi="${3}"
    local pho="${4}"
    local changed="${5}"
    local per="${6}"
    # Inside the container the target is a mount point, so its paths mean
    # nothing on the host; map them back to the directory it is mounted from,
    # which the host hands in as HOST_TARGET, before doubling the quotes, or a
    # quote in the path breaks both the match and the CSV column (see #1348).
    if [ -n "${HOST_TARGET}" ]; then
      case "${phi}" in
        "${TARGET}"/*) phi="${HOST_TARGET}/${phi#"${TARGET}"/}" ;;
      esac
      case "${pho}" in
        "${TARGET}"/*) pho="${HOST_TARGET}/${pho#"${TARGET}"/}" ;;
      esac
    fi
    printf '%s,"%s","%s",%s,%s\n' "${idx}" "${phi//\"/\"\"}" "${pho//\"/\"\"}" "${changed}" "${per}" >> "${csv}"
  fi
}

function atomic_write {
  # Run a command, capture its stdout into a temp file next to the target,
  # and atomically move it into place only when the command succeeds and
  # actually wrote something. A crashed command leaves no half-written file
  # behind that a later skip-if-newer check could mistake for a fresh result
  # (see #837), and a command that exits zero having written nothing is
  # refused the same way, instead of shipping an empty result downstream
  # (see #1039).
  local destination="${1}"
  shift
  local tmp="${destination}.tmp.$$"
  local code=0
  "${@}" > "${tmp}" || code=$?
  if [ "${code}" -eq 0 ] && [ -s "${tmp}" ]; then
    mv -f "${tmp}" "${destination}"
  else
    rm -f "${tmp}"
    return "$(( code == 0 ? 1 : code ))"
  fi
}

function now {
  # Current time in seconds with sub-second precision. macOS's BSD date has
  # no %N, so use perl's high-resolution clock when available (see #867).
  perl -MTime::HiRes=time -e 'printf "%.6f\n", time' 2>/dev/null || date '+%s'
}

function remint_taken_methods {
  # Re-mint method names that the class being optimized already declares
  # (see #1233, #1460). Phino seeds its generator identically on every run
  # and avoids only the names it minted itself, never the ones already
  # declared in the class, so a class owning a method named exactly like a
  # mint received a duplicate method and died at class load with
  # ClassFormatError. The rules cannot retry the name themselves: a rule
  # matches one subgraph of the document and the functions a where clause
  # may call are pure string operations with no access to the method table
  # of the class. This pass runs where the whole document is visible, after
  # the mints and before the materializers.
  #
  # Two kinds of mints pass through here. Rules 501 and 502 write theirs
  # into `target-method` bindings and rules 511/512 materialize them as
  # methods later in the pipeline: every such binding whose value is already
  # taken is rewritten to the same fresh candidate, and the bindings of one
  # firing are rewritten together, so rules 511/512 materialize the fresh
  # name and rules 601/701 reference it in the invokedynamic call site
  # without any further bookkeeping. The 1xx methodref rules and the 4xx
  # flatMap adapters (#1460) write theirs straight into `name ↦` of the
  # method the rule itself adds, plus the call sites that reference it: a
  # taken name there moves the same way, with two guards. The rule-minted
  # method is always synthetic (ACC_SYNTHETIC), which a hand-written method
  # never is, so only the synthetic block is renamed and a hand-written
  # method with the same name keeps its name; and the references follow only
  # from call-site blocks (an invoke opcode or a handle), never from a plain
  # constant, so a string that merely spells the mint is left alone.
  #
  # Every fresh candidate is drawn in the style the rules generate: only the
  # trailing four-digit suffix of the mint moves, retried until free against
  # the method names the document declares, the other mints of the run, and
  # the replacements already chosen by the earlier retries of the same pass.
  # When no candidate is free at all, the pass fails without replacing the
  # document: a class may declare every name of the suffix namespace, and
  # materializing a taken value would recreate the duplicate method anyway.
  local doc="${1}"
  local tmp="${doc}.remint.$$"
  local logf="${doc}.remint.log"
  rm -f "${logf}"
  # Atomic, like every other write of this script: a failed pass must leave
  # the document it was given intact (see #837).
  if ! awk -v logfile="${logf}" '
    # Whether the block the line hangs from is a call site: an invoke opcode
    # or a handle. These are the only blocks that reference a method by
    # name; a plain constant that merely spells the mint must stay as is.
    # Handles come in two spellings: a block that binds φ to Φ.jeo.handle,
    # and a target block whose children name the kind with a `handle ↦`
    # binding before the class and the method (rules 455-458 write the
    # latter, and a later rule re-spells it into the former).
    function is_callsite(lines, i,    indent, opener, j, jlead, lead) {
      match(lines[i], /^ */)
      indent = RLENGTH
      opener = 0
      for (j = i - 1; j >= 1; j--) {
        match(lines[j], /^ */)
        lead = RLENGTH
        if (lead < indent - 2) {
          break
        }
        if (lead == indent - 2 && lines[j] ~ /↦ ⟦$/) {
          opener = j
          break
        }
      }
      if (opener == 0) {
        return 0
      }
      match(lines[opener], /^ */)
      jlead = RLENGTH
      for (j = opener + 1; j <= n; j++) {
        match(lines[j], /^ */)
        lead = RLENGTH
        if (lead <= jlead) {
          break
        }
        if (lead == jlead + 2) {
          if (lines[j] ~ /^ *φ ↦ Φ\.jeo\.(opcode\.invoke|handle)/) {
            return 1
          }
          if (lines[j] ~ /^ *handle ↦ [0-9]/) {
            return 1
          }
        }
      }
      return 0
    }
    { lines[NR] = $0 }
    END {
      n = NR
      # Method names: a `name ↦ "..."` binding is a method name when its
      # enclosing block also binds φ to Φ.jeo.method. The class itself binds
      # φ to Φ.jeo.class, fields to Φ.jeo.field and inner-class records to
      # Φ.jeo.inner-class, and opcodes or bootstrap handles carry no `name`
      # binding at all, so those never join the taken set. A name declared by
      # a synthetic method goes into the retry set only: for the method-name
      # mints of the 1xx/4xx rules (#1460) the collision that has to be
      # repaired is the one against a name the user wrote, and every
      # hand-written method is non-synthetic, so only those count as
      # declarations (a synthetic family-shaped name that is not the own
      # mint of this run — javac writes `lambda$hone$N` for a method named
      # hone with thousands of lambdas — is outside the reach of these
      # repros and is not treated as a collision source).
      for (i = 1; i <= n; i++) {
        line = lines[i]
        if (match(line, /^ +name ↦ "/)) {
          match(line, /^ +/)
          indent = RLENGTH
          opener = 0
          for (j = i - 1; j >= 1; j--) {
            match(lines[j], /^ */)
            lead = RLENGTH
            if (lead < indent - 2) {
              break
            }
            if (lead == indent - 2 && lines[j] ~ /↦ ⟦$/) {
              opener = j
              break
            }
          }
          if (opener == 0) {
            continue
          }
          ismethod = 0
          synthetic = 0
          for (j = opener + 1; j <= n; j++) {
            match(lines[j], /^ */)
            lead = RLENGTH
            if (lead <= indent - 2) {
              break
            }
            if (lead == indent && lines[j] ~ /^ *φ ↦ Φ\.jeo\.method/) {
              ismethod = 1
            } else if (lead == indent && lines[j] ~ /^ +access ↦ [0-9]+\./) {
              if (match(lines[j], /[0-9]+\./)) {
                v = substr(lines[j], RSTART, RLENGTH - 1) + 0
                if (v % 8192 >= 4096) {
                  synthetic = 1
                }
              }
            }
          }
          if (ismethod) {
            q1 = index(line, "\"")
            rest = substr(line, q1 + 1)
            q2 = index(rest, "\"")
            taken[substr(rest, 1, q2 - 1)] = 1
            if (!synthetic) {
              declared[substr(rest, 1, q2 - 1)] = 1
            }
          }
        }
      }
      # The mints the rules left in this document, in document order:
      for (i = 1; i <= n; i++) {
        line = lines[i]
        if (match(line, /^ +target-method ↦ "/)) {
          q1 = index(line, "\"")
          rest = substr(line, q1 + 1)
          q2 = index(rest, "\"")
          value = substr(rest, 1, q2 - 1)
          if (!(value in seen)) {
            seen[value] = 1
            values[vc++] = value
          }
        }
      }
      # Retry every taken mint, starting with the suffix right after the one
      # the rules drew, and give all bindings of one firing the same value:
      for (v = 0; v < vc; v++) {
        name = values[v]
        if (!(name in taken)) {
          continue
        }
        if (!match(name, /^.*[^0-9][0-9][0-9][0-9][0-9]$/)) {
          print "target-method value " name " does not carry a mint suffix, left as is" >> logfile
          continue
        }
        prefix = substr(name, 1, length(name) - 4)
        digits = substr(name, length(name) - 3) + 0
        chosen = ""
        for (attempt = 0; attempt < 10000; attempt++) {
          digits = (digits + 1) % 10000
          candidate = sprintf("%s%04d", prefix, digits)
          if (!(candidate in taken) && !(candidate in seen) && !(candidate in freshmap)) {
            chosen = candidate
            break
          }
        }
        if (chosen == "") {
          # Every candidate in the suffix namespace is already declared by
          # the class or minted by the rules (or picked as a replacement
          # above), so no collision-free name exists; leaving the taken
          # value in place would let the materializers create a duplicate
          # method, so the pass refuses and the document is not replaced.
          print "no free mint candidate for " name " in the four-digit suffix namespace of " prefix ", refusing to re-mint" >> logfile
          exit 1
        }
        freshmap[name] = chosen
        # Reserve the replacement at once: the retry of the next taken mint
        # starts from the same suffix and would otherwise converge on the
        # very same name, since freshmap is keyed by the original name.
        seen[chosen] = 1
        print "Re-minted taken target-method " name " as " chosen >> logfile
      }
      # The method-name mints of the 1xx methodref rules and the 4xx flatMap
      # adapters (#1460): a `name ↦` binding of a mint family whose value the
      # class already declares. The binding must hang from a synthetic
      # Φ.jeo.method block to count as a mint — the hand-written twin of the
      # same name is not synthetic and stays untouched.
      for (i = 1; i <= n; i++) {
        line = lines[i]
        if (line !~ /^ +name ↦ "(lambda\$hone\$|flatadapt_)[0-9]+"/) {
          continue
        }
        q1 = index(line, "\"")
        rest = substr(line, q1 + 1)
        q2 = index(rest, "\"")
        value = substr(rest, 1, q2 - 1)
        if (!(value in declared) || value in freshmap) {
          continue
        }
        match(line, /^ +/)
        indent = RLENGTH
        opener = 0
        for (j = i - 1; j >= 1; j--) {
          match(lines[j], /^ */)
          lead = RLENGTH
          if (lead < indent - 2) {
            break
          }
          if (lead == indent - 2 && lines[j] ~ /↦ ⟦$/) {
            opener = j
            break
          }
        }
        if (opener == 0) {
          continue
        }
        ismethod = 0
        synthetic = 0
        for (j = opener + 1; j <= n; j++) {
          match(lines[j], /^ */)
          lead = RLENGTH
          if (lead <= indent - 2) {
            break
          }
          if (lead == indent && lines[j] ~ /^ *φ ↦ Φ\.jeo\.method/) {
            ismethod = 1
          } else if (lead == indent && lines[j] ~ /^ +access ↦ [0-9]+\./) {
            if (match(lines[j], /[0-9]+\./)) {
              v = substr(lines[j], RSTART, RLENGTH - 1) + 0
              if (v % 8192 >= 4096) {
                synthetic = 1
              }
            }
          }
        }
        if (!ismethod || !synthetic) {
          continue
        }
        if (value in mintline) {
          # Two synthetic blocks declaring one taken name cannot be told
          # apart from their references, so the pass refuses rather than
          # guessing which one the call sites mean.
          print "two synthetic methods declare the taken mint " value ", refusing to re-mint" >> logfile
          exit 1
        }
        mintline[value] = i
        mint_at[i] = 1
        mints[mc++] = value
      }
      # Retry the taken method-name mints, starting with the suffix right
      # after the one the rules drew, exactly like the target-method mints
      # above:
      for (x = 0; x < mc; x++) {
        name = mints[x]
        # These mints spell the rule number right before the drawn suffix
        # ("lambda$hone$103" + "8152"), so the character before the last
        # four digits is a digit — the target-method check above cannot be
        # reused verbatim; the family prefix plus at least four digits is
        # what they all look like.
        if (!match(name, /^(lambda\$hone\$|flatadapt_)[0-9]*[0-9][0-9][0-9][0-9]$/)) {
          print "method name " name " does not carry a mint suffix, left as is" >> logfile
          continue
        }
        prefix = substr(name, 1, length(name) - 4)
        digits = substr(name, length(name) - 3) + 0
        chosen = ""
        for (attempt = 0; attempt < 10000; attempt++) {
          digits = (digits + 1) % 10000
          candidate = sprintf("%s%04d", prefix, digits)
          if (!(candidate in taken) && !(candidate in seen) && !(candidate in freshmap)) {
            chosen = candidate
            break
          }
        }
        if (chosen == "") {
          print "no free mint candidate for " name " in the four-digit suffix namespace of " prefix ", refusing to re-mint" >> logfile
          exit 1
        }
        freshmap[name] = chosen
        seen[chosen] = 1
        print "Re-minted taken method name " name " as " chosen >> logfile
      }
      for (i = 1; i <= n; i++) {
        line = lines[i]
        if (match(line, /^ +target-method ↦ "/)) {
          q1 = index(line, "\"")
          rest = substr(line, q1 + 1)
          q2 = index(rest, "\"")
          value = substr(rest, 1, q2 - 1)
          if (value in freshmap) {
            lines[i] = substr(line, 1, q1) freshmap[value] substr(line, q1 + length(value) + 1)
          }
        } else if (match(line, /^ +[^ ]+ ↦ "/)) {
          q1 = index(line, "\"")
          rest = substr(line, q1 + 1)
          q2 = index(rest, "\"")
          value = substr(rest, 1, q2 - 1)
          if (value in freshmap && ((i in mint_at) || is_callsite(lines, i))) {
            lines[i] = substr(line, 1, q1) freshmap[value] substr(line, q1 + length(value) + 1)
          }
        }
        print lines[i]
      }
    }
  ' "${doc}" > "${tmp}" || ! [ -s "${tmp}" ] || ! mv -f "${tmp}" "${doc}"; then
    rm -f "${tmp}"
    if [ -s "${logf}" ]; then
      cat "${logf}" >&2
    fi
    rm -f "${logf}"
    echo "Re-minting taken method names in ${doc} failed" >&2
    return 1
  fi
  if [ -s "${logf}" ]; then
    cat "${logf}"
  fi
  rm -f "${logf}"
}

# The rules that materialize a method from a `target-method` binding (rules
# 511 and 512). Everything before them may mint such bindings; the re-mint
# pass must run once, after the mints and before the first of them:
function is_materializing_rule {
  case "${1##*/}" in
    511-*|512-*) return 0 ;;
  esac
  return 1
}

function q {
  # Bash-compatible quoting of a single argument (portable printf %q).
  printf '%q' "${1}"
}

if [ "${HONE_DEBUG}" == 'true' ]; then
  set -x
fi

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

IFS=' ' read -r -a rules <<< "${HONE_RULES}"

# A fingerprint of everything that changes the result of a rewrite, except the
# input file itself: the Hone, jeo and Phino versions, rules, their content, and
# the options.
# It is stored next to the output and compared on the next run, so an edited rule or a
# changed option is not skipped (see #943). The rules are fingerprinted by
# content, not by modification time, and named by their path under the rules
# directory, not by the absolute one, because the host path writes them out of
# the jar into a fresh temporary directory before every run, which gives them
# both a new mtime and a new prefix every time and would keep the skip from
# ever firing (see #1119). The extra rules are named by their path under the
# "hone-extra" directory, because the host path copies them into a fresh
# temporary directory too (see #1186).
# The parent computes it and passes it down, because every self-invocation per
# file would otherwise run this loop and one cksum per rule again (see #1208).
stamp="${HONE_STAMP}"
if [ -z "${stamp}" ]; then
stamp="${PHINO_VERSION}|${JEO_VERSION}|${HONE_VERSION}|${HONE_GREP_IN}|${HONE_SMALL_STEPS}|${HONE_MAX_CYCLES}|${HONE_MAX_DEPTH}"
for rule in "${rules[@]}"; do
  name="${rule#*/rules/}"
  stamp="${stamp}|${name#*/hone-extra/}"
  if [ -f "${rule}" ]; then
    stamp="${stamp}|$(cksum < "${rule}")"
  fi
done
fi
HONE_STAMP="${stamp}"
export HONE_STAMP

function rewrite {
  idx=${1}
  phi=${2}
  pho=${3}
  xi=${4}
  xo=${5}
  phinopts=()
  if [ "${HONE_DEBUG}" == 'true' ]; then
    phinopts+=(--log-level=debug)
  fi
  mkdir -p "$(dirname "${phi}")"
  mkdir -p "$(dirname "${pho}")"
  mkdir -p "$(dirname "${xo}")"
  mark="${xo}.stamp"
  # The seal comes from the class file, not from the XMIR: jeo never writes the
  # same XMIR twice, its "time" attribute and label names change every run (see #1338).
  cls="${TARGET}/${HONE_CLASSES}/${xi#"${HONE_XMIR_IN}"/}"
  cls="${cls%.xmir}.class"
  if [ -f "${cls}" ]; then
    seal="${stamp}|$(cksum < "${cls}")"
  else
    seal="${stamp}|$(cksum < "${xi}")"
  fi
  fresh=false
  if [ -f "${mark}" ] && [ "$(cat "${mark}")" == "${seal}" ] && [ -f "${xo}" ]; then
    if [ ! -f "${phi}" ]; then
      # There are no intermediates, because grep-in excluded this file the
      # previous time and the output is a plain copy of the input.
      fresh=true
    elif [ -f "${pho}" ] && [ "${pho}" -nt "${phi}" ] && [ "${xo}" -nt "${pho}" ]; then
      fresh=true
    fi
  fi
  if [ "${fresh}" == 'true' ]; then
    echo "Output $(basename "${xo}") was made from the same input $(basename "${xi}") all the way through the chain, with the same rules and options; skipping transformation for ${idx}"
    statistics_row "${statistics_csv}" "${idx}" "${phi}" "${pho}" 0 0
    return
  fi
  if verbosely; then
    echo "Next ${idx} XMIR is ${xi} ($(du -sh "${xi}" | cut -f1))"
  fi
  if [ -n "${HONE_GREP_IN}" ]; then
    rc=0
    grep_in_check "${HONE_GREP_IN}" "${xi}" || rc=$?
    if [ "${rc}" -eq 2 ]; then
      echo "The grep-in pattern '${HONE_GREP_IN}' is invalid (grep exited with code 2); refusing to skip classes blindly" >&2
      exit 1
    fi
    if [ "${rc}" -ne 0 ]; then
      cp "${xi}" "${xo}"
      printf '%s' "${seal}" > "${mark}"
      echo "No grep-in match for ${idx} $(basename "${xi}") ($(du -sh "${xi}" | cut -f1)), skipping"
      statistics_row "${statistics_csv}" "${idx}" "${phi}" "${pho}" 0 0
      return
    fi
  fi
  atomic_write "${phi}" phino rewrite "${phinopts[@]}" --input=xmir --sweet "${xi}"
  if verbosely; then
    echo "Converted ${idx} XMIR ($(du -sh "${xi}" | cut -f1)) to $(basename "${phi}") ($(du -sh "${phi}" | cut -f1))"
  fi
  rm -f "${pho}".*
  pos=0
  start=$(now)
  if [ "${HONE_SMALL_STEPS}" == "true" ]; then
    if verbosely; then
      echo "Applying ${#rules[@]} rule(s) one by one to ${idx} $(basename "${phi}")..."
    fi
    cp "${phi}" "${pho}"
    width=${#rules[@]}
    width=${#width}
    if [ "${width}" -lt 2 ]; then
      width=2
    fi
    reminted=false
    for rule in "${rules[@]}"; do
      m=$(basename "${rule}")
      m="${m%.*}"
      if [ "${reminted}" == 'false' ] && is_materializing_rule "${m}"; then
        # The mints exist by now and the methods they name are not
        # materialized yet: this is where a taken `target-method` gets
        # retried, so rules 511/512 materialize the fresh name (see #1233).
        remint_taken_methods "${pho}"
        reminted=true
      fi
      pos=$(( pos + 1 ))
      t="${pho}.$(printf "%0${width}d" "${pos}")"
      atomic_write "${t}" phino rewrite "${phinopts[@]}" --max-cycles "${HONE_MAX_CYCLES}" --max-depth "${HONE_MAX_DEPTH}" --preserve-order --sweet --rule "${rule}" "${pho}"
      if verbosely; then
        if cmp -s "${pho}" "${t}"; then
          echo "  No changes made by '${m}' to $(basename "${t}")"
        else
          echo "  $(diff "${pho}" "${t}" | grep -cE '^>') lines changed by '${m}' in $(basename "${t}")"
        fi
      fi
      cp "${t}" "${pho}"
    done
  else
    # In big steps all rules are offered to phino at once, so there is no
    # on-disk document between the rules that mint `target-method` names and
    # the rules that materialize them. The walk is split at the first
    # materializer (511/512): the first half mints, the re-mint pass retries
    # the taken names, the second half materializes. Within one pass of the
    # rule list the split does not reorder anything, and with the built-in
    # rule set no rule of the first half can fire on the output of the second
    # half, so the result is the walk the single call would have produced
    # (see #1233).
    shared=(rewrite "${phinopts[@]}" --max-cycles "${HONE_MAX_CYCLES}" --max-depth "${HONE_MAX_DEPTH}" --preserve-order --sweet)
    before=()
    after=()
    splitting=false
    for rule in "${rules[@]}"; do
      if is_materializing_rule "${rule}"; then
        splitting=true
      fi
      if [ "${splitting}" == 'true' ]; then
        after+=("--rule=${rule}")
      else
        before+=("--rule=${rule}")
      fi
    done
    if [ "${#before[@]}" -gt 0 ] && [ "${#after[@]}" -gt 0 ]; then
      atomic_write "${pho}.pre" phino "${shared[@]}" "${before[@]}" "${phi}"
      remint_taken_methods "${pho}.pre"
      atomic_write "${pho}" phino "${shared[@]}" "${after[@]}" "${pho}.pre"
      rm -f "${pho}.pre"
    else
      atomic_write "${pho}" phino "${shared[@]}" "${before[@]}" "${after[@]}" "${phi}"
    fi
  fi
  s_size=$(du -sh "${xi}" | cut -f1)
  s_lines=$(wc -l < "${pho}" | xargs)
  per=$(perl -E 'my ($lines, $end, $from) = @ARGV; my $secs = $end - $from; $secs = 0.001 if $secs < 0.001; say int($lines / $secs)' "${s_lines}" "$(now)" "${start}")
  changed=0
  if cmp -s "${phi}" "${pho}"; then
    echo "No changes in ${idx} $(basename "${pho}"): ${s_size}, ${s_lines} lines, ${per} lps"
    # Nothing a rule produced, so the output stays the very XMIR jeo printed:
    # phino's own printer drifts from it, the class would then look changed to
    # the assembly filter and lose the attributes XMIR cannot carry (see #1343).
    # Atomic, so a torn copy cannot be trusted under the stamp written below.
    atomic_write "${xo}" cat "${xi}"
  else
    changed=$(diff "${phi}" "${pho}" | awk '/^>/ { a++ } /^</ { d++ } END { print (a > d ? a : d) + 0 }' || true)
    echo "Modified ${idx} $(basename "${phi}") (${s_size}): ${changed}/${s_lines} lines changed, ${per} lps"
    atomic_write "${xo}" phino rewrite "${phinopts[@]}" --output=xmir --omit-listing --omit-comments "${pho}"
  fi
  # The row goes in only once the output is written, so a file that runs out
  # of time in the last step gets the row of the timeout branch, with nothing
  # changed, and not this one (see #1211).
  statistics_row "${statistics_csv}" "${idx}" "${phi}" "${pho}" "${changed}" "${per}"
  if verbosely; then
    echo "Converted PHI to ${idx} $(basename "${xo}") ($(du -sh "${xo}" | cut -f1))"
  fi
  if verbosely; then
    if cmp -s "${xi}" "${xo}"; then
      echo "No changes made to ${idx} $(basename "${xi}")"
    else
      echo "Changes made to ${idx} $(basename "${xi}"): $(diff "${xi}" "${xo}" | grep -cE '^>') lines"
    fi
  fi
  printf '%s' "${seal}" > "${mark}"
}

# Kill a process together with its whole descendant tree, escalating from a
# given signal towards the leader. Children are signalled before their parents
# so that nothing is reparented to init and left running. Used so that a
# timed-out rewrite does not orphan the phino process it spawned (see #727).
function kill_tree {
  local sig="${1}"
  local root="${2}"
  local child
  for child in $(pgrep -P "${root}" 2>/dev/null || true); do
    kill_tree "${sig}" "${child}"
  done
  kill "-${sig}" "${root}" 2>/dev/null || true
}

# Stop the worker that "rewrite_with_timeout" launched in its own session,
# together with its watchdog, when this script itself is signalled. It lives at
# the top level, since shellcheck cannot see a trap reaching a nested function.
function stop_worker {
  kill_tree TERM "${sid}"
  kill -TERM "-${sid}" 2>/dev/null || true
  if [ -n "${watchdog:-}" ]; then
    kill_tree TERM "${watchdog}"
  fi
  sleep "${HONE_KILL_GRACE:-10}"
  kill_tree KILL "${sid}"
  kill -KILL "-${sid}" 2>/dev/null || true
  rm -f "${flag}"
  exit 143
}

function rewrite_with_timeout {
  idx=${1}
  phi=${2}
  pho=${3}
  xi=${4}
  xo=${5}
  start=$(now)
  code=0
  # GNU "timeout" sends its signal only to its direct child (the bash
  # re-invocation of this script), not to the phino process that the "rewrite"
  # function launches in the foreground. On timeout that phino is reparented to
  # init and keeps burning CPU, and across a large run these orphans accumulate
  # until the optimize never converges (#727). To avoid that we run the worker
  # in its own session via "setsid" and, when the deadline passes, terminate the
  # whole process group (and any stragglers in its tree) so phino dies too.
  flag=$(mktemp)
  rm -f "${flag}"
  "${SETSID}" --wait bash "${0}" rewrite "$@" &
  sid=$!
  group=""
  trap stop_worker TERM INT HUP
  for _ in $(seq 1 100); do
    group=$(ps -o pgid= -p "${sid}" 2>/dev/null | tr -d ' ') || true
    [ -n "${group}" ] && break
    kill -0 "${sid}" 2>/dev/null || break
    sleep 0.05
  done
  (
    sleep "${HONE_TIMEOUT}"
    : > "${flag}"
    if [ -n "${group}" ]; then
      kill_tree TERM "${sid}"
      kill -TERM "-${group}" 2>/dev/null || true
      sleep "${HONE_KILL_GRACE:-10}"
      kill_tree KILL "${sid}"
      kill -KILL "-${group}" 2>/dev/null || true
    fi
  ) &
  watchdog=$!
  wait "${sid}" || code=$?
  # If the deadline fired, the watchdog is mid-escalation (TERM → grace →
  # KILL) and killing it here would orphan phino again (#727, #863) — so only
  # stop it when it is still in its initial sleep, i.e. the worker finished
  # before the deadline.
  if [ ! -f "${flag}" ]; then
    # The watchdog is a subshell with a separate sleep child. Killing only
    # the shell leaves that sleep orphaned until the timeout expires (see #933).
    kill_tree TERM "${watchdog}"
  fi
  wait "${watchdog}" 2>/dev/null || true
  # The worker finishing and the deadline passing are independent events, so
  # both can be true for a file that finished just as the watchdog fired. The
  # exit code decides: a worker that exited normally wrote its output, and
  # copying the input over it would ship the class unoptimized (#893).
  if [ "${code}" -eq 0 ]; then
    rm -f "${flag}"
  elif [ -f "${flag}" ]; then
    rm -f "${flag}"
    sec=$(perl -E "say int($(now) - ${start})")
    echo "Timeout in ${idx} $(basename "${xi}") ($(du -sh "${xi}" | cut -f1)) after ${sec} seconds"
    # The killed worker had no chance to remove the temp file of its
    # atomic_write, so it is swept here (see #1038). The same goes for the
    # intermediates of the split walk and of the re-mint pass: a worker
    # killed inside the first half leaves the ".pre" document (with the
    # temp file of its own atomic_write) and the scratch files the pass
    # writes next to it, and a worker killed inside the pass in small
    # steps leaves its ".remint" scratch next to the output (see #1233).
    rm -f "${phi}".tmp.* "${pho}".tmp.* "${pho}".pre* "${pho}".remint.* "${xo}".tmp.*
    # The stamp of an earlier run would let a later run take the copied
    # input for a finished rewrite and skip it (see #1210).
    rm -f "${xo}.stamp"
    cp "${xi}" "${xo}"
    # The worker was killed before it wrote its row, so the file gets one here,
    # with nothing changed, since the input is what ships (see #1211).
    statistics_row "${statistics_csv}" "${idx}" "${phi}" "${pho}" 0 0
  else
    rm -f "${flag}"
    sec=$(perl -E "say int($(now) - ${start})")
    echo "Failure (exit code ${code}) in ${idx} $(basename "${xi}") ($(du -sh "${xi}" | cut -f1)) after ${sec} seconds; refusing to copy it through unoptimized" >&2
    exit "${code}"
  fi
}

function grep_in_check {
  # Verify a grep-in pattern against a file. The exit code mirrors grep -E:
  # 0 = the pattern matched, 1 = no match, 2 = the pattern is invalid.
  local rc=0
  grep -qE -e "${1}" -- "${2}" || rc=$?
  return "${rc}"
}

if [ "${1}" == 'rewrite' ]; then
  rewrite "${@:2}"
  exit
fi

if [ "${1}" == 'rewrite_with_timeout' ]; then
  rewrite_with_timeout "${@:2}"
  exit
fi

if [ "${1}" == 'grep_in_check' ]; then
  grep_in_check "${2}" "${3}"
  exit
fi

if [ ! -d "${HONE_XMIR_IN}" ]; then
  echo "The source directory '${HONE_XMIR_IN}' does not exist"
  exit 1
fi
verbose "Source directory with XMIR files: ${HONE_XMIR_IN}"

if [ -z "${HONE_RULES}" ]; then
  echo "No rules specified in the \$HONE_RULES environment variable"
  exit 1
fi

mkdir -p "${HONE_FROM}"
verbose "Source directory for PHI files: ${HONE_FROM}"

mkdir -p "${HONE_TO}"
verbose "Target directory for PHI files: ${HONE_TO}"

mkdir -p "${HONE_XMIR_OUT}"
verbose "Output directory for XMIR files: ${HONE_XMIR_OUT}"

# The output of a class that is no longer disassembled must not be assembled
# back (see #948), while the output of every other class stays for the skip
# check above (see #1032).
find "${HONE_XMIR_OUT}" -name '*.xmir' -type f | while IFS= read -r o; do
  if [ ! -f "${HONE_XMIR_IN}/${o#"${HONE_XMIR_OUT}"/}" ]; then
    rm -f "${o}" "${o}.stamp"
  fi
done

statistics_header "${statistics_csv}"

echo "Hone version: ${HONE_VERSION}"

echo "Phino version: $(phino --version | xargs)"

if [ "${HONE_TIMEOUT}" -lt 5 ]; then
  echo "Timeout is too low: ${HONE_TIMEOUT} seconds"
  exit 1
fi
echo "Timeout: ${HONE_TIMEOUT} seconds"

if [ -z "${SETSID}" ]; then
  echo "The 'setsid' utility is required to enforce the per-file timeout, can't rewrite"
  exit 1
fi
if ! command -v pgrep >/dev/null 2>&1; then
  echo "The 'pgrep' utility is required to enforce the per-file timeout, can't rewrite"
  exit 1
fi

echo "Using ${#rules[@]} rewriting rule(s)"

if [ -n "${HONE_GREP_IN}" ]; then
  echo "Grep-in: ${HONE_GREP_IN}"
fi

files=$(find "$("${RP}" "${HONE_XMIR_IN}")" -name '*.xmir' -type f -exec "${RP}" --relative-to="${HONE_XMIR_IN}" {} \; | LC_ALL=C sort)
if [ -z "${files}" ]; then
  echo "No XMIR files to process"
  exit 0
fi
total=$(echo "${files}" | wc -l | xargs)
tasks=${TARGET}/hone-tasks.txt
mkdir -p "$(dirname "${tasks}")"
rm -f "${tasks}"
verbose "Found ${total} XMIR file(s) to process"
idx=0
while IFS= read -r f; do
  idx=$(( idx + 1 ))
  f=${f%.*}
  phi="${HONE_FROM}/${f}.phi"
  pho="${HONE_TO}/${f}.phi"
  xi="${HONE_XMIR_IN}/${f}.xmir"
  xo="${HONE_XMIR_OUT}/${f}.xmir"
  i="${idx}/${total}"
  printf "bash %s rewrite_with_timeout %s %s %s %s %s\n" "$(q "${0}")" "$(q "${i}")" "$(q "${phi}")" "$(q "${pho}")" "$(q "${xi}")" "$(q "${xo}")" >> "${tasks}"
done <<< "${files}"

threads=${HONE_THREADS}
if [ -z "${threads}" ] || [ "${threads}" == '0' ]; then
  threads=$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 1)
  echo "Using ${threads} threads, by the number of CPU cores"
fi

start=$(now)
if [ "${threads}" -eq 1 ]; then
  echo "Starting to rewrite ${total} file(s)..."
  while IFS= read -r cmd <&3; do
    env bash -c "${cmd}" < /dev/null
  done 3< "${tasks}"
else
  if ! parallel --version >/dev/null; then
    echo "The system doesn't have GNU Parallel installed, can't rewrite in ${threads} threads"
    exit 1
  fi
  echo "Starting to rewrite ${total} file(s) in ${threads} thread(s)..."
  export PARALLEL_HOME=${TARGET}/parallel
  mkdir -p "${PARALLEL_HOME}"
  parallel --record-env
  parallel "--joblog=${PARALLEL_HOME}/tasks.log" --will-cite \
    "--max-procs=${threads}" \
    --env _ \
    --halt-on-error=now,fail=1 --halt=now,fail=1 < "${tasks}"
fi
echo "Finished rewriting ${total} file(s) in $(perl -E "say int($(now) - ${start})") seconds"
