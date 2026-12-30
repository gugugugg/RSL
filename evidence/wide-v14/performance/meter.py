"""Observe an SDK session without dropping either copy of an MCP result."""
import os
import shutil
import threading
import time
from pathlib import Path

import psutil


def elapsed(start):
    return (time.perf_counter_ns() - start) / 1e6


class Pipe:
    def __init__(self, stream, requests):
        self.stream = stream
        self.requests = requests
        self.count = 0

    def __getattr__(self, key):
        return getattr(self.stream, key)

    def write(self, text):
        # SDK uses UTF-8, text mode, default newline translation.
        size = len(text.replace("\n", os.linesep).encode("utf-8"))
        self.count += size
        self.requests.append(dict(request=text, requestBytes=size, responseBytes=0))
        return self.stream.write(text)

    def readline(self):
        line = self.stream.buffer.readline()
        self.count += len(line)
        self.requests[-1]["responseBytes"] += len(line)
        return line.decode("utf-8")


def instrument(client_class):
    class Measured(client_class):
        def _send(self, message):
            process = self._process
            if not isinstance(process.stdin, Pipe):
                self.requests = []
                process.stdin = Pipe(process.stdin, self.requests)
                process.stdout = Pipe(process.stdout, self.requests)
            super()._send(message)

        def counters(self):
            return self._process.stdin.count, self._process.stdout.count

    return Measured


class Stage:
    def __init__(self, output, client, kind):
        self.output, self.client, self.kind = output, client, kind

    def __enter__(self):
        self.before = self.client.counters()
        self.start = time.perf_counter_ns()

    def __exit__(self, typ, value, tb):
        duration = elapsed(self.start)
        after = self.client.counters()
        self.output[self.kind] = dict(ms=duration, requestBytes=after[0] - self.before[0],
                                      responseBytes=after[1] - self.before[1], returned=typ is None)


class Monitor:
    """Sample simultaneous RSS. OS lifetime peaks stay separate from per-edit peaks."""
    def __init__(self, pid, volume, interval):
        self.root = psutil.Process(pid)
        self.client = psutil.Process()
        self.volume = volume
        self.interval = interval
        self.stop = threading.Event()
        self.worker = threading.Thread(target=self._poll, daemon=True)
        self.values = {}
        self.series = []
        self.errors = set()
        self.samples = self.peak = self.client_peak = 0
        self.initial = self.free_min = shutil.disk_usage(volume).free

    def _measure(self):
        members = [self.root, *self.root.children(recursive=True)]
        total = 0
        for process in members:
            try:
                info = process.memory_info()
                total += info.rss
                key = f"{process.pid}/{process.create_time()}"
                if key not in self.values:
                    flags = [v for v in process.cmdline() if v.startswith(("-Xmx", "-XX:ActiveProcessorCount",
                             "-XX:TieredStopAtLevel", "-XX:+Use", "-XX:CompileThresholdScaling", "-XX:CICompilerCount"))]
                    self.values[key] = dict(pid=process.pid, name=process.name(), tool=process.pid == self.root.pid,
                                            flags=flags, armPeakRss=0)
                row = self.values[key]
                row["armPeakRss"] = max(row["armPeakRss"], info.rss)
                if hasattr(info, "peak_wset"):
                    row["processLifetimePeakWorkingSet"] = info.peak_wset
            except psutil.NoSuchProcess:
                continue
            except psutil.Error as ex:
                self.errors.add(type(ex).__name__)
        self.samples += 1
        self.peak = max(self.peak, total)
        client_rss = self.client.memory_info().rss
        self.client_peak = max(self.client_peak, client_rss)
        free = shutil.disk_usage(self.volume).free
        self.free_min = min(self.free_min, free)
        self.series.append((time.perf_counter_ns(), total, client_rss, free))

    def _sample(self):
        try:
            self._measure()
        except (psutil.Error, OSError) as ex:
            self.errors.add(type(ex).__name__)

    def _poll(self):
        while not self.stop.wait(self.interval):
            self._sample()

    def start(self):
        self._sample()
        self.worker.start()

    def finish(self):
        self.stop.set()
        self.worker.join()
        self._sample()
        return dict(processTreePeakRss=self.peak, sdkPeakRss=self.client_peak, samples=self.samples,
                    processSamples=list(self.values.values()), samplingErrors=sorted(self.errors),
                    volumeFreeBefore=self.initial, volumeFreeMinimum=self.free_min,
                    volumeFreeDropBytes=self.initial - self.free_min)

    def report(self, start, row, receipts):
        samples = [[(tick - start) / 1e6, tree, sdk, free] for tick, tree, sdk, free in self.series]
        receipts["memory"] = dict(columns=["ms", "processTreeRss", "sdkRss", "volumeFreeBytes"], samples=samples)
        if samples:
            row["combinedPeakRss"] = max(tree + sdk for _, tree, sdk, _ in samples)
        if "firstMs" in row:
            before = [s for s in samples if s[0] <= row["firstMs"]]
            if before:
                row.update(firstProcessTreePeakRss=max(s[1] for s in before),
                           firstSdkPeakRss=max(s[2] for s in before),
                           firstCombinedPeakRss=max(s[1] + s[2] for s in before))


def tree_size(directory):
    total = 0
    for root, _, names in os.walk(directory):
        for name in names:
            file = Path(root) / name
            if file.is_file():
                total += file.stat().st_size
    return total
