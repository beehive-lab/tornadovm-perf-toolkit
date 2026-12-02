# SPDX-License-Identifier: Apache-2.0
"""User settings, stored as JSON in the per-user config directory."""
from __future__ import annotations

import json
from dataclasses import asdict, dataclass, field
from pathlib import Path

from platformdirs import user_config_dir, user_data_dir

APP_NAME = "tornadovm-perf-toolkit"


@dataclass
class Settings:
    tornado_sdk: str = ""  # empty: use TORNADO_SDK / PATH
    java_home: str = ""  # empty: use JAVA_HOME / PATH
    tool_paths: dict[str, str] = field(default_factory=dict)  # tool id -> executable or install folder
    sessions_dir: str = ""  # empty: per-user data directory
    remote_hosts: list[str] = field(default_factory=list)  # ssh destinations, e.g. "me@gpu-server"
    remote_command: str = "tornado-perf"  # how to start tornado-perf on remote hosts

    @property
    def sessions_path(self) -> Path:
        return Path(self.sessions_dir) if self.sessions_dir else Path(user_data_dir(APP_NAME)) / "sessions"

    @property
    def projects_path(self) -> Path:
        return self.sessions_path.parent / "projects"

    @staticmethod
    def default_file() -> Path:
        return Path(user_config_dir(APP_NAME)) / "settings.json"

    @classmethod
    def load(cls, path: Path | None = None) -> "Settings":
        path = path or cls.default_file()
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return cls()
        known = {k: v for k, v in data.items() if k in cls.__dataclass_fields__}
        return cls(**known)

    def save(self, path: Path | None = None) -> None:
        path = path or self.default_file()
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(asdict(self), indent=2), encoding="utf-8")

    def update(self, data: dict) -> "Settings":
        for key, value in data.items():
            if key in self.__dataclass_fields__:
                setattr(self, key, value)
        return self

    def to_dict(self) -> dict:
        return {**asdict(self), "sessions_path": str(self.sessions_path), "projects_path": str(self.projects_path)}
