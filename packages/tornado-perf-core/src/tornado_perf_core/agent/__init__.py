# SPDX-License-Identifier: Apache-2.0
"""Agent API: profiling as tools for AI agents (see docs/AGENT_API.md).

``AgentApi`` holds the operations; ``mcp`` serves them over stdio (``tornado-perf mcp``) and
``tornado-perf --json agent call`` runs one of them from the command line."""
from .api import AGENT_API_VERSION, AgentApi, tool_definitions
from .errors import AgentError
from .policy import Policy

__all__ = ["AGENT_API_VERSION", "AgentApi", "AgentError", "Policy", "tool_definitions"]
