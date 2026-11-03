#!/bin/bash
# Assembles a case-study folder: the program, everything generation writes for it, and a
# proof on every condition that has one.
#
#   tools/export-case-study.sh <program.rcs> <proofs file | -> <destination>
#
# A condition file holds its own proofs, one per part, each between (* PROOF-BEGIN <part> *)
# and (* PROOF-END <part> *), and generating into a folder again keeps every proof written there - carried to the condition
# it was written for, or archived under archive/ if that condition is gone or changed. So the
# folder is generated into as it is, never emptied first.
#
# A proofs file, if given, is written into the files of the conditions it names that hold no
# proof yet; from then on the files are where the proofs are kept. A condition with no proof
# is left with `sorry`, because a case study should show what is open as plainly as what is
# closed - never a proof that was not actually run.
#
# A ROOT is written alongside, so the folder builds as one session.
set -e

SOURCE="${1:?usage: export-case-study.sh <program.rcs> <proofs file | -> <destination>}"
PROOF_FILE="${2:?a proofs file to import, e.g. tools/palletStation.proofs, or - for none}"
DEST="${3:?where to write the case study}"
JAR="${JAR:-target/ReflexVCG-1.0-jar-with-dependencies.jar}"

export LC_ALL=C
[ -f "$JAR" ] || { echo "no $JAR - run mvn package -DskipTests"; exit 1; }

mkdir -p "$DEST"
IMPORT=()
if [ "$PROOF_FILE" != "-" ]; then
  PROOF_FILE=$(cd "$(dirname "$PROOF_FILE")" && pwd)/$(basename "$PROOF_FILE")
  IMPORT=(--import-proofs "$PROOF_FILE")
  cp "$PROOF_FILE" "$DEST/"
fi
java -jar "$JAR" -s "$SOURCE" -o "$DEST" "${IMPORT[@]}" | tail -4
cp "$SOURCE" "$DEST/"

PREFIX=$(basename "$(ls "$DEST"/*_VC*.thy "$DEST"/*_LOOP*.thy 2>/dev/null | head -1)" | sed 's/_[A-Z]*_\{0,1\}[0-9a-f]*\.thy//')
THEORY="${PREFIX}Theory"

# Whether a condition file holds a proof: anything but sorry between its markers, once the
# comments are taken out.
has_proof() {
  perl -0777 -ne '
    my $any = 0;
    while (/\(\* PROOF-BEGIN(?: \S+)? \*\)\n(.*?)\(\* PROOF-END(?: \S+)? \*\)/sg) {
      my $p = $1;
      1 while $p =~ s/\(\*(?:(?!\(\*|\*\)).)*\*\)//sg;
      $p =~ s/^\s+|\s+$//g;
      $any = 1 unless ($p eq "" || $p eq "sorry");
    }
    exit($any ? 0 : 1);' "$1"
}

proved=0
open=0
for f in "$DEST"/${PREFIX}_*.thy; do
  if has_proof "$f"; then
    proved=$((proved + 1))
  else
    open=$((open + 1))
  fi
done

{ echo "session $PREFIX = HOL +"
  echo "  options [document = false, quick_and_dirty]"
  echo "  theories"
  echo "    ReflexBase ReflexLemmas ReflexPatterns ReflexTemporal"
  echo "    $THEORY LoopInvariants Requirements"
  [ -f "$DEST/ExtraInvariants.thy" ] && echo "    ExtraInvariants"
  for f in "$DEST"/${PREFIX}_*.thy; do echo "    $(basename "${f%.thy}")"; done
} > "$DEST/ROOT"

echo "$DEST: $proved conditions with a proof, $open left open"
