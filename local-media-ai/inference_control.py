"""Host-wide admission and failure isolation for the single-process inference gateway."""
import asyncio
from collections import deque
import ctypes
import logging
import os
import time
from dataclasses import dataclass
from pathlib import Path

log = logging.getLogger("vidmind.resources")
MIB = 1024 ** 2


def host_free():
    """Return available RAM and remaining commit in MiB, not pagefile disk usage."""
    if os.name == "nt":
        class Memory(ctypes.Structure):
            _fields_ = [("length", ctypes.c_uint32), ("load", ctypes.c_uint32)] + [
                (n, ctypes.c_uint64) for n in
                ("total", "available", "commitLimit", "commitFree", "virtual", "virtualFree", "extended")
            ]
        status = Memory()
        status.length = ctypes.sizeof(status)
        if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(status)):
            raise ctypes.WinError()
        return status.available // MIB, status.commitFree // MIB
    fields = {}
    for line in Path("/proc/meminfo").read_text().splitlines():
        key, value = line.split(":", 1)
        fields[key] = int(value.split()[0]) // 1024
    # On Linux overcommit makes CommitLimit unreliable. Use available RAM and swap.
    return fields["MemAvailable"], fields["MemAvailable"] + fields.get("SwapFree", 0)


@dataclass(frozen=True)
class Free:
    ram: int
    commit: int
    gpu: int | None

    def level(self):
        if self.ram < 1024 or self.commit < 1536:
            return "memory"
        if self.gpu is not None and self.gpu < 384:
            return "vram"
        if self.ram < 4096 or self.commit < 4096 or (self.gpu is not None and self.gpu < 1536):
            return "limited"
        return "normal"


class Blocked(Exception):
    def __init__(self, reason, seconds=60):
        self.reason = reason
        self.seconds = seconds
        super().__init__(reason)


def failure_reason(error):
    message = str(error).lower()
    if (isinstance(error, MemoryError) or getattr(error, "winerror", None) == 1455
            or "winerror 1455" in message or "bad_alloc" in message):
        return "memory"
    if any(x in message for x in ("cuda", "cudnn", "cublas", "device-side assert")):
        return "cuda"
    if "out of memory" in message or "allocate memory" in message:
        return "memory"
    return "failures"


class Governor:
    """All state changes run on the asyncio loop, including executor completion callbacks."""

    def __init__(self, sample, limits, clock=time.monotonic, cooldown=60):
        self.sample = sample
        self.limits = limits
        self.clock = clock
        self.cooldown = cooldown
        self.active = dict.fromkeys(limits, 0)
        self.waiting = dict.fromkeys(limits, 0)
        self.queue = deque()
        self.errors = dict.fromkeys(limits, 0)
        self.reason = None
        self.until = 0
        self.probing = False
        self.last = None
        self.sample_at = 0
        self.level = "normal"
        self.recover_at = 0

    def refresh(self):
        now = self.clock()
        if self.last is None or now >= self.sample_at:
            try:
                self.last = self.sample()
            except Exception as exc:
                self.trip("cuda" if failure_reason(exc) == "cuda" else "monitor", exc)
                raise Blocked(self.reason, self.cooldown) from exc
            self.sample_at = now + 1
            level = self.last.level()
            if level != "normal":
                self.recover_at = now + 5
            elif now < self.recover_at:
                level = "limited"
            if self.level != level:
                log.info("inference pressure %s -> %s free_mib=%s", self.level, level, self.last)
                self.level = level

    def trip(self, reason, error=None):
        self.reason = reason
        self.until = self.clock() + self.cooldown
        if error is not None:
            log.warning(
                "inference circuit open reason=%s cooldown=%ss error=%s: %s",
                reason,
                self.cooldown,
                type(error).__name__,
                error,
            )
        else:
            log.warning("inference circuit open reason=%s cooldown=%ss", reason, self.cooldown)

    def admit(self, lane, ticket=None):
        now = self.clock()
        if self.reason and (now < self.until or self.probing or sum(self.active.values())):
            raise Blocked(self.reason, max(1, int(self.until - now + 0.999)))
        # Do not trip on a transient allocation while the ASR worker is busy.
        if self.active[lane] >= self.limits[lane]:
            return False
        self.refresh()
        if self.level in ("memory", "vram"):
            self.trip(self.level)
            raise Blocked(self.reason, self.cooldown)
        if self.level == "limited" and (sum(self.active.values()) or
                                        (self.queue and self.queue[0] is not ticket)):
            return False
        if self.reason:
            self.probing = True
        self.active[lane] += 1
        return True

    def finish(self, lane, error):
        self.active[lane] -= 1
        self.sample_at = 0  # Recheck after releasing the model working set.
        probe = self.probing
        self.probing = False
        if error is None:
            self.errors[lane] = 0
            if probe:
                log.info("inference circuit recovered")
                self.reason = None
                self.errors = dict.fromkeys(self.limits, 0)
            return
        self.errors[lane] += 1
        reason = failure_reason(error)
        if reason != "failures" or probe or self.errors[lane] >= 3:
            self.trip(reason, error)

    def report(self):
        # A recovered service must let Compose start the client that sends the first probe.
        # Sampling a busy GPU can mistake temporary workspace allocations for lasting pressure.
        if not sum(self.active.values()) and (not self.reason or self.clock() >= self.until):
            try:
                self.refresh()
            except Blocked:
                pass
        cooling = self.reason and (self.clock() < self.until or self.probing)
        return {
            "pressure": self.level,
            "freeMiB": vars(self.last) if self.last else None,
            "active": dict(self.active), "waiting": dict(self.waiting),
            "maxConcurrent": 0 if cooling or self.level in ("memory", "vram")
            else 1 if self.level == "limited" else sum(self.limits.values()),
            "circuit": "closed" if not self.reason else
                       "open" if self.clock() < self.until else "half-open",
            "reason": self.reason, "retryAfter": max(0, int(self.until - self.clock() + 0.999)),
        }

    async def run(self, lane, executor, fn, *args):
        if self.reason and (self.clock() < self.until or self.probing):
            raise Blocked(self.reason, max(1, int(self.until - self.clock() + 0.999)))
        if self.waiting[lane] >= 3 * self.limits[lane]:
            raise Blocked("busy", 2)
        ticket = object()
        self.queue.append(ticket)
        self.waiting[lane] += 1
        try:
            deadline = self.clock() + 45
            while not self.admit(lane, ticket):
                if self.clock() >= deadline:
                    raise Blocked("busy", 2)
                await asyncio.sleep(0.15)
        finally:
            self.queue.remove(ticket)
            self.waiting[lane] -= 1
        try:
            future = asyncio.get_running_loop().run_in_executor(executor, fn, *args)
        except BaseException as exc:
            self.finish(lane, exc)
            raise

        # A disconnected HTTP client cannot free a running worker or hide a CUDA fault.
        def done(job):
            self.finish(lane, asyncio.CancelledError() if job.cancelled() else job.exception())
        future.add_done_callback(done)
        try:
            return await asyncio.shield(future)
        except Exception as exc:
            if self.reason:
                raise Blocked(self.reason, self.cooldown) from exc
            raise
