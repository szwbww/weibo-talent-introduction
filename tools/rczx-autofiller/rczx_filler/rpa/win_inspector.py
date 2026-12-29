from __future__ import annotations

import json
import sys
import time
from pathlib import Path
from typing import Any, Dict, List


def dump_rczx_ui_tree(rczx_exe_path: Path, out_json: Path) -> Path:
    """
    Windows diagnostic helper: launches (or attaches to) RCZX2025.exe with pywinauto(backend='uia')
    and exports the complete Qt5 Accessibility / UIA widget tree to JSON so exact AutomationId / ClassName
    selectors can be locked down in 1 pass on a real Windows machine.
    """
    if sys.platform != "win32":
        raise RuntimeError("inspect-win 仅能在 Windows 环境下运行（需调用 Windows UI Automation）。")

    from pywinauto import Application  # type: ignore

    app = Application(backend="uia").start(str(rczx_exe_path), work_dir=str(rczx_exe_path.parent))
    time.sleep(3.5)

    windows_dump: List[Dict[str, Any]] = []
    for win in app.windows():
        win_info: Dict[str, Any] = {
            "title": win.window_text(),
            "class_name": win.element_info.class_name,
            "control_type": win.element_info.control_type,
            "automation_id": win.element_info.automation_id,
            "children": [],
        }
        for desc in win.descendants():
            ei = desc.element_info
            win_info["children"].append({
                "name": ei.name,
                "class_name": ei.class_name,
                "control_type": ei.control_type,
                "automation_id": ei.automation_id,
                "rect": [ei.rectangle.left, ei.rectangle.top, ei.rectangle.right, ei.rectangle.bottom],
            })
        windows_dump.append(win_info)

    out_json.parent.mkdir(parents=True, exist_ok=True)
    out_json.write_text(json.dumps(windows_dump, ensure_ascii=False, indent=2), encoding="utf-8")
    return out_json
