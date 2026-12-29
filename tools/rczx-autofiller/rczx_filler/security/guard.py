from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Protocol


@dataclass(frozen=True)
class GuardResult:
    allowed: bool
    mode: str
    reason: str = ""
    device_serial: str = ""


class RuntimeGuard(Protocol):
    """
    Extension seam for USB flash drive execution restriction.
    v1 Test edition uses NoopRuntimeGuard; production USB edition plugs in UsbHardwareGuard
    (checking Windows GetDriveTypeW == DRIVE_REMOVABLE + USB PNPDeviceID hardware serial +
    HMAC/Ed25519 signature in .sysdata/license.key).
    """

    def verify(self, app_root: Path) -> GuardResult:
        ...


class NoopRuntimeGuard:
    """Default guard for v1 testing on macOS and Windows."""

    def verify(self, app_root: Path) -> GuardResult:
        return GuardResult(
            allowed=True,
            mode="TEST_NOOP",
            reason="测试版：未启用U盘物理序列号校验（已预留 RuntimeGuard 接口）",
        )


def get_runtime_guard() -> RuntimeGuard:
    return NoopRuntimeGuard()
