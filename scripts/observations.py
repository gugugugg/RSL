"""Read a native run from a directory or a zipfile.Path without extracting a second original."""
import gzip
import io
import json
import re
from contextlib import contextmanager


EMBEDDED = "observations.embedded/1"
EVENTS = {"inventory.operations/1", "inventory.flows/1"}
HISTORY = "history.rsev"
PLAIN = "observations.json"


def require(condition, message):
    if not condition:
        raise ValueError(message)


class Stream:
    """Parse containers incrementally. Only a single sample, event or selected field is decoded at once."""
    decoder = json.JSONDecoder()
    special = re.compile(r'["\\]')

    def __init__(self, file):
        self.file, self.buf, self.pos = file, "", 0
        self.copy = None

    @contextmanager
    def check_copy(self, path):
        """The native writer embeds the original JSON verbatim. Compare as the parser consumes it."""
        if not path.is_file():
            yield
            return
        with path.open(encoding="utf-8-sig") as source:
            self.peek()
            self.copy, self.start = source, self.pos
            try:
                yield
                self._compare()
                require(all(not block.strip() for block in iter(lambda: source.read(524288), "")), "ORIGINALS_CONFLICT")
            finally:
                self.copy = None

    def _compare(self):
        if self.copy:
            require(self.copy.read(self.pos - self.start) == self.buf[self.start:self.pos], "ORIGINALS_CONFLICT")
            self.start = 0

    def more(self):
        self._compare()
        chunk = self.file.read(512 * 1024)
        require(chunk, "truncated JSON record")
        self.buf = self.buf[self.pos:] + chunk
        self.pos = 0

    def peek(self):
        while True:
            if self.pos == len(self.buf):
                self.more()
            ch = self.buf[self.pos]
            if ch not in " \t\r\n":
                return ch
            self.pos += 1

    def take(self, ch):
        require(self.peek() == ch, "expected JSON " + ch)
        self.pos += 1

    def value(self):
        self.peek()
        while True:
            try:
                item, end = self.decoder.raw_decode(self.buf, self.pos)
                if end < len(self.buf):
                    self.pos = end
                    return item
            except json.JSONDecodeError as exc:
                if exc.pos < len(self.buf) - 12 and not exc.msg.startswith("Unterminated string"):
                    raise
            self.more()

    def fields(self):
        self.take("{")
        if self.peek() != "}":
            while True:
                key = self.value()
                self.take(":")
                yield key
                if self.peek() == "}":
                    break
                self.take(",")
        self.take("}")

    def indices(self):
        self.take("[")
        if self.peek() != "]":
            index = 0
            while True:
                yield index
                if self.peek() == "]":
                    break
                self.take(",")
                index += 1
        self.take("]")

    def rows(self):
        for index in self.indices():
            yield index, self.value()

    def skip(self):
        ch = self.peek()
        if ch == "{":
            for _ in self.fields():
                self.skip()
        elif ch == "[":
            for _ in self.indices():
                if self.peek() in ('"', '['):
                    self.skip()
                else:
                    self.value()
        elif ch == '"':
            self.take('"')
            while True:
                token = self.special.search(self.buf, self.pos)
                if token is None:
                    self.pos = len(self.buf)
                    self.more()
                else:
                    self.pos = token.end()
                    if token[0] == '"':
                        return
                    if self.pos == len(self.buf):
                        self.more()
                    self.pos += 1
        else:
            self.value()

    def select(self, fields):
        data = {}
        for key in self.fields():
            if key in fields:
                data[key] = self.value()
            else:
                self.skip()
        return data

    def finish(self):
        require(not self.buf[self.pos:].strip() and all(not block.strip() for block in iter(lambda: self.file.read(524288), "")),
                "trailing JSON data")


def declared(summary):
    available = EMBEDDED in summary.get("capabilities", ())
    required = EMBEDDED in summary.get("requiredCapabilities", ())
    require(available == required, "EMBEDDED_DECLARATION_MISMATCH")
    return required


def is_embedded(report, packed):
    expected = declared(report.get("history", {}))
    require(expected == (report.get("trace") == HISTORY), "EMBEDDED_DECLARATION_MISMATCH")
    if expected:
        require(packed.is_file(), "MISSING_EMBEDDED_HISTORY")
        return True
    if packed.is_file():
        # A broken optional history does not invalidate a legacy plain original.
        try:
            with packed.open("rb") as source, gzip.GzipFile(fileobj=source) as data, io.TextIOWrapper(data, encoding="utf-8-sig") as file:
                stream = Stream(file)
                for field in stream.fields():
                    if field == "index":
                        index = stream.value()
                        break
                    stream.skip()
                else:
                    return False
        except (OSError, EOFError, ValueError):
            return False
        require(not declared(index), "EMBEDDED_DECLARATION_MISMATCH")
    return False


def check_events(record, index=False):
    known = EVENTS | {EMBEDDED} if index else EVENTS
    for name in record.get("requiredCapabilities", ()):
        require(name in known, "UNSUPPORTED_REQUIRED_EVENT " + name)


def check_history(history, revision, has_operations):
    check_events(history)
    require(history.get("semanticRevision", "rsl-1.0-draft.2") == revision, "SEMANTIC_REVISION trial history")
    if revision != "rsl-1.0-draft.2":
        require(has_operations and EVENTS.issubset(history.get("capabilities", ())), "MISSING_REQUIRED_EVENT")


def check_binding(report, index, raw, branch, trials):
    """trials contains only the per-trial counts and snapshots, also for streaming readers."""
    require(declared(index) and declared(report.get("history", {})), "EMBEDDED_DECLARATION_MISMATCH")
    require(report["history"] == index and report["trace"] == index["file"] == HISTORY, "HISTORY_SUMMARY_MISMATCH")
    check_events(index, index=True)
    check_events(raw)
    revision = raw.get("semanticRevision", "rsl-1.0-draft.2")
    require(revision in ("rsl-1.0-draft.2", "rsl-1.0-draft.3", "rsl-1.0-draft.4"), "SEMANTIC_REVISION")
    for record in (report, index):
        require(record.get("semanticRevision", "rsl-1.0-draft.2") == revision, "SEMANTIC_REVISION")
    modern = revision != "rsl-1.0-draft.2"
    require(index["format"] == ("rsl.events/3" if modern else "rsl.events/2"), "HISTORY_FORMAT")
    if modern:
        for key in ("capabilities", "requiredCapabilities"):
            require(EVENTS.issubset(index[key]), "HISTORY_CAPABILITIES")
    for key in ("runId", "specId", "designId", "candidateId", "profileId", "planId", "advancedGt"):
        field = "fixtureId" if key == "candidateId" and "fixtureId" in report else key
        require(report[field] == raw[key], "HISTORY_RUN_MISMATCH " + key)
    require(index["runId"] == raw["runId"], "HISTORY_RUN_MISMATCH")
    require(report.get("branch") == branch, "BRANCH_MISMATCH")
    require(trials and index["trials"] == trials, "TRIAL_SUMMARY_MISMATCH")
    if "logicTrace" in raw:
        flags = raw["logicTrace"]
        internal = flags["internal"]
        require(flags["eventScope"] == index["eventScope"] and internal["count"] == index["internalEvents"]
                and ("payload" in internal) == index["internalEventsEmbedded"], "HISTORY_SUMMARY_MISMATCH logicTrace")


def member_directory(directory):
    """Follow only a checked, single-member convenience report."""
    if directory.is_file() and directory.name in ("report.json", HISTORY):
        directory = directory.parent
    if not (directory / "runs").is_dir() or not (directory / "report.json").is_file():
        return directory
    root = json.loads((directory / "report.json").read_bytes())
    trace = root.get("trace", "")
    if not trace.startswith("runs/"):
        return directory
    run = root["runId"]
    require(re.fullmatch(r"[a-zA-Z0-9_-]+", run) and trace == f"runs/{run}/{HISTORY}", "HISTORY_RUN_MISMATCH")
    member = directory / "runs" / run
    if hasattr(directory, "resolve"):
        require(member.resolve() == directory.resolve() / "runs" / run, "HISTORY_RUN_MISMATCH")
    root["trace"] = HISTORY
    require(root == json.loads((member / "report.json").read_bytes()), "HISTORY_SUMMARY_MISMATCH")
    return member


def read_original(directory):
    """For the small probes. R16 uses the same binding checks with its streaming parser."""
    directory = member_directory(directory)
    plain, packed, manifest = (directory / name for name in (PLAIN, HISTORY, "report.json"))
    report = json.loads(manifest.read_bytes()) if manifest.is_file() else {}
    if not is_embedded(report, packed):
        raw = json.loads(plain.read_bytes())
        check_events(raw)
        for trial in raw.get("trials", ()):
            check_events(trial.get("history", {}))
        return raw
    with packed.open("rb") as source, gzip.GzipFile(fileobj=source) as src:
        archive = json.load(src)
    raw = archive["observations"]
    trials = []
    for trial in raw["trials"]:
        history = trial.get("history", {})
        check_history(history, raw.get("semanticRevision", "rsl-1.0-draft.2"), isinstance(history.get("operations"), list))
        trials.append(dict(trial=trial["id"], duration=trial["duration"], samples=len(trial.get("samples", ())),
                           events=len(trial.get("events", ())), snapshots=history.get("snapshots", [])))
    check_binding(report, archive["index"], raw, archive.get("branch"), trials)
    if plain.is_file():
        require(json.loads(plain.read_bytes()) == raw, "ORIGINALS_CONFLICT")
    return raw
