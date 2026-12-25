#!/bin/sh
# tools/tune.sh engine.jar name=value... : each value alone against the defaults.
jar=$1; shift
for kv in "$@"; do
    python3 -I "$(dirname "$0")/match.py" --a "java -Xmx256m -XX:+UseSerialGC -Djv.$kv -jar $jar" --b "java -Xmx256m -XX:+UseSerialGC -jar $jar" \
        --aopt Hash=16 --bopt Hash=16 --nodes 12000 --games 500 --elo0 0 --elo1 15 --name "$(echo $kv | tr = _)" --out results/tune
done
