#!/bin/sh
# tools/nets.sh engine.jar reference.bin candidate.bin... : each network against the reference, same program.
jar=$1; ref=$2; shift 2
for n in "$@"; do
    name=$(basename "$n" .bin)
    python3 -I "$(dirname "$0")/match.py" --a "java -Xmx256m -XX:+UseSerialGC -Djavarda.net=$n -jar $jar" --b "java -Xmx256m -XX:+UseSerialGC -Djavarda.net=$ref -jar $jar" \
        --aopt Hash=16 --bopt Hash=16 --nodes 12000 --games 500 --elo0 0 --elo1 15 --name $name --out results/nets
done
