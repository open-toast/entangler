"""The events of a `jfr print` listing, one at a time."""
import re

SAMPLES = ("jdk.ExecutionSample", "jdk.NativeMethodSample")
FIELD = re.compile(r"\s+(\w+) = (.*)")
FRAME = re.compile(r"\s+([\w.$<>\-]+)\(.*\)")


def events(lines, kinds):
    """Yields each event of the given kinds as its kind, its fields by name and its frames from the innermost out."""
    kind = None
    for line in lines:
        name = line.split(" ", 1)[0]
        if name in kinds:
            kind, fields, frames = name, {}, []
        elif kind is None:
            continue
        elif line.startswith("}"):
            yield kind, fields, frames
            kind = None
        else:
            frame = FRAME.match(line)
            if frame:
                frames.append(frame.group(1))
            else:
                field = FIELD.match(line)
                if field:
                    fields[field.group(1)] = field.group(2)


def thread(value):
    """The name in a thread field, or None when the field is missing or names no thread."""
    match = re.match(r'"([^"]*)"', value or "")
    return match.group(1) if match else None
