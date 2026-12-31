"""No GPU or model required."""
import asyncio
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor

from inference_control import Blocked, Free, Governor


class ResourceTests(unittest.TestCase):
    def setUp(self):
        self.now = 1
        self.free = Free(6000, 6500, 3600)
        self.g = Governor(lambda: self.free, {"asr": 1}, lambda: self.now)

    def test_wait_for_running_asr_then_resample(self):
        self.assertTrue(self.g.admit("asr"))
        self.free = Free(5000, 5000, 371)
        self.now += 2
        self.assertFalse(self.g.admit("asr"))
        self.assertIsNone(self.g.reason)
        self.g.finish("asr", None)
        self.free = Free(6000, 6500, 2980)
        self.assertTrue(self.g.admit("asr"))
        self.assertEqual(2980, self.g.last.gpu)

    def test_windows_commit_and_vram_stop_before_allocation(self):
        for free, reason in ((Free(2800, 900, 2200), "memory"),
                             (Free(8000, 6000, 100), "vram"),
                             (Free(500, 9000, None), "memory")):
            self.free = free
            self.now += 90
            with self.assertRaises(Blocked) as blocked:
                self.g.admit("asr")
            self.assertEqual(reason, blocked.exception.reason)
            self.assertEqual(0, sum(self.g.active.values()))

    def test_cuda_trips_on_first_fault_and_only_one_probe_runs(self):
        self.g.admit("asr")
        self.g.finish("asr", RuntimeError("CUDA error: unknown error"))
        self.assertEqual("open", self.g.report()["circuit"])
        with self.assertRaises(Blocked):
            self.g.admit("asr")
        self.now += 61
        self.assertTrue(self.g.admit("asr"))
        with self.assertRaises(Blocked):
            self.g.admit("asr")
        self.g.finish("asr", RuntimeError("[WinError 1455]"))
        self.assertEqual("memory", self.g.reason)
        self.now += 61
        self.assertTrue(self.g.admit("asr"))
        self.g.finish("asr", None)
        self.assertEqual("closed", self.g.report()["circuit"])

    def test_health_allows_probe_after_resources_recover(self):
        self.free = Free(8000, 6500, 200)
        with self.assertRaises(Blocked):
            self.g.admit("asr")
        self.assertEqual(0, self.g.report()["maxConcurrent"])
        self.now += 61
        self.assertEqual(0, self.g.report()["maxConcurrent"])
        self.free = Free(8000, 6500, 2800)
        self.now += 2
        status = self.g.report()
        self.assertEqual("half-open", status["circuit"])
        self.assertEqual(1, status["maxConcurrent"])
        self.assertTrue(self.g.admit("asr"))
        self.assertEqual(0, self.g.report()["maxConcurrent"])
        self.g.finish("asr", None)
        self.assertEqual("closed", self.g.report()["circuit"])

    def test_repeat_errors_count_per_model(self):
        for _ in range(3):
            self.g.admit("asr")
            self.g.finish("asr", ValueError("worker error"))
        with self.assertRaises(Blocked):
            self.g.admit("asr")

    def test_cpu_only_and_monitor_failure(self):
        self.free = Free(6000, 6000, None)
        self.assertTrue(self.g.admit("asr"))
        self.g.finish("asr", None)
        self.g.sample = lambda: 1 / 0
        self.now += 3
        self.assertEqual("monitor", self.g.report()["reason"])


class InferenceTests(unittest.IsolatedAsyncioTestCase):
    async def test_cancel_keeps_permit_until_actual_completion(self):
        governor = Governor(lambda: Free(6000, 6000, 3000), {"asr": 1})
        event = threading.Event()
        with ThreadPoolExecutor(1) as pool:
            task = asyncio.create_task(governor.run("asr", pool, event.wait, 2))
            await asyncio.sleep(.03)
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task
            self.assertEqual(1, governor.active["asr"])
            event.set()
            self.assertTrue(await governor.run("asr", pool, lambda: True))
            self.assertEqual(0, governor.active["asr"])

    async def test_queued_job_does_not_run_after_cuda_fault(self):
        governor = Governor(lambda: Free(6000, 6000, 3000), {"asr": 1})
        invoked = []
        def fail():
            raise RuntimeError("CUDA error")
        with ThreadPoolExecutor(1) as pool:
            results = await asyncio.gather(
                governor.run("asr", pool, fail), governor.run("asr", pool, invoked.append, 1),
                return_exceptions=True)
        self.assertTrue(all(isinstance(x, Blocked) for x in results))
        self.assertEqual([], invoked)
        self.assertEqual(0, sum(governor.active.values()))
        self.assertEqual(0, sum(governor.waiting.values()))
