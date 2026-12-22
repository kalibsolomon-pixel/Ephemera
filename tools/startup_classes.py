"""Write the list of classes StartupWarmup loads ahead of the main thread.

Start the game once per Minecraft version with

    -Dephemera.mixin.disable=StartupBeginMixin -Xlog:class+load:file=classes.log

join a world, quit, and pass the logs, newest version last:

    python tools/startup_classes.py src/client/resources/ephemera-startup-classes.txt 26.2.log 26.4.1.log

The order of the first log is kept. A class only another log has goes after the class it followed there.
The library classes before the empty line are kept. StartupWarmupTest names any that are missing.
"""
import re
import sys

LINE = re.compile(r"\] ((?:net\.minecraft|com\.mojang\.(?:blaze3d|math|realmsclient|renderpearl))\.\S+) source: ")


def classes(path):
    names, started = [], False
    with open(path, encoding="utf-8", errors="replace") as log:
        for line in log:
            match = LINE.search(line)
            if not match:
                continue
            name = match.group(1)
            started = started or name == "net.minecraft.client.main.Main"
            # Lambdas and other hidden classes have no name to load them by.
            if started and "/" not in name and "$$" not in name:
                names.append(name)
    return list(dict.fromkeys(names))


def merge(first, second):
    known, extra, last = set(first), {}, None
    for name in second:
        if name in known:
            last = name
        else:
            extra.setdefault(last, []).append(name)
    merged = extra.get(None, [])
    for name in first:
        merged.append(name)
        merged += extra.get(name, [])
    return merged


if __name__ == "__main__":
    out, *logs = sys.argv[1:]
    result = classes(logs[0])
    for log in logs[1:]:
        result = merge(result, classes(log))
    with open(out, encoding="utf-8") as file:
        libraries = file.read().split("\n\n")[0]
    with open(out, "w", encoding="utf-8", newline="\n") as file:
        file.write(libraries + "\n\n" + "\n".join(result) + "\n")
    print(len(result), "classes")
