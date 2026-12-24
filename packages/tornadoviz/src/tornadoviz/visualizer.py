# SPDX-License-Identifier: Apache-2.0
import re
import networkx as nx
import plotly.graph_objects as go
from dataclasses import dataclass, field
from typing import List, Dict, Set, Optional, Tuple
import pandas as pd
from collections import defaultdict

# Data Classes for representing the TornadoVM bytecode structure
@dataclass
class BytecodeOperation:
    """Represents a single bytecode operation"""
    operation: str  # e.g., ALLOC, TRANSFER_HOST_TO_DEVICE, etc.
    objects: List[str] = field(default_factory=list)  # Object references
    size: int = 0
    batch_size: int = 0
    task_name: str = ""
    event_list: int = -1
    offset: int = 0
    status: str = ""  # For DEALLOC status (Persisted/Freed)

@dataclass
class MemoryObject:
    """Tracks a memory object through its lifecycle"""
    object_id: str  # Hash ID
    object_type: str
    size: int = 0
    allocated_in_graph: str = ""
    current_status: str = "Unknown"  # Allocated, Transferred, Persisted, Freed
    allocation_op_index: int = -1
    deallocation_op_index: int = -1
    used_in_graphs: Set[str] = field(default_factory=set)
    transfer_history: List[Tuple[str, str, int]] = field(default_factory=list)  # (type, graph_id, op_index)

@dataclass
class TaskGraph:
    """Represents a TornadoVM task graph"""
    graph_id: str  # Extracted from the log
    device: str
    thread: str
    operations: List[BytecodeOperation] = field(default_factory=list)
    dependencies: Dict[str, List[str]] = field(default_factory=lambda: defaultdict(list))  # Graph -> [objects]
    objects_produced: Set[str] = field(default_factory=set)  # Objects created or modified
    objects_consumed: Set[str] = field(default_factory=set)  # Objects used but not created
    tasks: List[str] = field(default_factory=list)  # Named tasks in this graph

# Above these counts, add_vlines leaves out the lines or their labels: the browser takes
# minutes to draw thousands of shapes and annotations, and overlapping labels are unreadable.
MAX_BOUNDARY_LINES = 500
MAX_BOUNDARY_LABELS = 50


LABELS_SHOWN = 8


def add_vlines(fig, lines, dash, color, font_size, position, what):
    """Adds vertical lines with labels in one layout update.

    fig.add_vline copies and re-validates every existing shape and annotation on each
    call, so a loop of n calls is O(n^2): minutes for a few hundred lines, hours for
    the tens of thousands of task boundaries in an LLM's bytecode log.

    Returns a note naming what was left out (what: e.g. "task"), or None.
    """
    if len(lines) > MAX_BOUNDARY_LINES:
        return f"{len(lines):,} {what} boundaries not drawn"
    note = None
    if len(lines) > MAX_BOUNDARY_LABELS:
        note = f"{len(lines):,} {what} boundaries drawn without labels"
    top = position == "top"
    shapes = [dict(type="line", xref="x", yref="paper", x0=x, x1=x, y0=0, y1=1,
                   line=dict(dash=dash, color=color, width=2)) for x, _ in lines]
    # Every boundary gets its line; at most LABELS_SHOWN evenly spaced ones get a name, so
    # names do not pile up (an LLM runs dozens of task graphs per token). The colour follows
    # the chart theme (light or dark).
    step = max(1, -(-len(lines) // LABELS_SHOWN))
    annotations = [dict(x=x, xref="x", y=1 if top else 0, yref="paper", text=text,
                        showarrow=False, yanchor="bottom" if top else "top", xanchor="left",
                        textangle=-35, font=dict(size=font_size))
                   for i, (x, text) in enumerate(lines) if i % step == 0] if note is None else []
    fig.update_layout(shapes=list(fig.layout.shapes) + shapes,
                      annotations=list(fig.layout.annotations) + annotations)
    if annotations:  # room for the slanted names, above the plot (under the title) or below it
        margin = fig.layout.margin
        if top:
            fig.update_layout(margin=dict(t=max(margin.t or 0, 130)), title=dict(y=0.98, yanchor="top"))
        else:
            fig.update_layout(margin=dict(b=max(margin.b or 0, 110)))
    return note


def with_notes(title, notes):
    """Appends add_vlines notes to a chart title as a subtitle."""
    notes = [n for n in notes if n]
    return title + ("<br><sup>" + "; ".join(notes) + "</sup>" if notes else "")


MEMORY_TIMELINE_HELP = (
    "Memory operations across task graphs. Vertical lines separate task graphs; "
    "green = allocation, blue = host-to-device, purple = device-to-host, red = deallocation, "
    "orange = device buffer. Dot size is proportional to the amount of memory involved."
)


ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]")


TABLE_HINT = ("This bytecode log is in the table layout of TornadoVM 8.3.1 and later, which TornadoViz cannot read. "
              "Run again with --printBytecodes=legacy.")


def is_table(log_content: str) -> bool:
    """A log in the table layout that TornadoVM prints by default from 8.3.1 (and none in the one read here)."""
    text = ANSI.sub("", log_content)
    return "TornadoVM bytecodes \u00b7 plan " in text and not re.search(r"running\s+bytecodes\s+for", text, re.IGNORECASE)


def load_log(log_content: str) -> "TornadoVisualizer":
    """Parse a TornadoVM bytecode log (``--printBytecodes`` output) and return the analysis.
    Terminal colour codes (printed by some TornadoVM builds) are ignored."""
    log_content = ANSI.sub("", log_content)
    visualizer = TornadoVisualizer()
    visualizer.parse_log(log_content)
    return visualizer


class TornadoVisualizer:
    """Main class for parsing and visualizing TornadoVM bytecode logs"""
    
    def __init__(self):
        self.task_graphs = []
        self.memory_objects = {}
        self.dependency_graph = nx.DiGraph()
        self.bytecode_details = []  # For detailed bytecode visualization
    
    def parse_log(self, log_content: str) -> None:
        """Parse the TornadoVM bytecode log and extract task graphs"""
        # Split the log into sections for each task graph
        pattern = r"Interpreter instance running bytecodes for\s*:?(.*?)bc:\s+END"
        graph_sections = re.findall(pattern, log_content, re.DOTALL | re.IGNORECASE)
        
        for i, section in enumerate(graph_sections):
            graph_name = f"TaskGraph_{i}"
            # Try to extract graph name from task names if possible
            task_match = re.search(r"task ([\w\.]+)\.", section)
            if task_match:
                graph_name = task_match.group(1)
                
            self._parse_task_graph(section, graph_name)
            
        # Build dependencies after all graphs are parsed
        self._build_dependencies()
        
    def _parse_task_graph(self, section: str, graph_id: str) -> None:
        """Parse a single task graph section"""
        # Extract device and thread info
        device_match = re.search(r"^\s*(.+?)\s+Running in thread:\s*(.*?)\s*$", section, re.MULTILINE)
        if not device_match:
            # If we somehow miss the device line, don't bail; keep parsing ops anyway.
            device = "Unknown Device"
            thread = "Unknown Thread"
        else:
            device = device_match.group(1).strip()
            thread = device_match.group(2).strip()

        task_graph = TaskGraph(graph_id=graph_id, device=device, thread=thread)
        
        # Parse bytecode operations
        bc_pattern = r"bc:\s+(\w+)\s+(.*?)$"
        global_op_index = sum(len(g.operations) for g in self.task_graphs)
        
        # Track tasks in this graph
        tasks = set()
        
        for op_match in re.finditer(bc_pattern, section, re.MULTILINE):
            op_type = op_match.group(1)
            op_details = op_match.group(2)
            
            # Create and add the operation
            operation = self._parse_operation(op_type, op_details)
            task_graph.operations.append(operation)
            
            # Track task names from LAUNCH operations
            if op_type == "LAUNCH" and operation.task_name:
                tasks.add(operation.task_name)
            
            # Store bytecode details for visualization
            self.bytecode_details.append({
                "TaskGraph": graph_id,
                "Operation": op_type,
                "Details": op_details,
                "GlobalIndex": global_op_index,
                "Objects": ", ".join(operation.objects),
                "TaskName": operation.task_name
            })
            global_op_index += 1
            
            # Track objects and tasks
            self._process_operation(operation, task_graph)
        
        # Add discovered tasks to the graph
        task_graph.tasks = list(tasks) if tasks else [f"{graph_id}_main"]
            
        self.task_graphs.append(task_graph)
    
    def _parse_operation(self, op_type: str, op_details: str) -> BytecodeOperation:
        """Parse a single bytecode operation"""
        operation = BytecodeOperation(operation=op_type)
        
        if op_type == "ALLOC":
            # Extract object reference and size
            obj_match = re.search(r"([\w\.]+@[0-9a-f]+) on\s+.*?, size=(\d+), batchSize=(\d+)", op_details)
            if obj_match:
                operation.objects.append(obj_match.group(1))
                operation.size = int(obj_match.group(2))
                operation.batch_size = int(obj_match.group(3))
                
        elif op_type.startswith("TRANSFER"):
            # Extract object reference and size
            obj_match = re.search(r"\[(0x[0-9a-f]+|Object Hash Code=0x[0-9a-f]+)\] ([\w\.]+@[0-9a-f]+) on\s+.*?, size=(\d+), batchSize=(\d+)", op_details)
            if obj_match:
                operation.objects.append(obj_match.group(2))
                operation.size = int(obj_match.group(3))
                operation.batch_size = int(obj_match.group(4))
                
                # Extract event list if present
                event_match = re.search(r"\[event list=(-?\d+)\]", op_details)
                if event_match:
                    operation.event_list = int(event_match.group(1))
                    
        elif op_type == "LAUNCH":
            # Extract task name - modified to capture the full task name
            task_match = re.search(r"task ([\w\.]+) - ([\w\.]+) on", op_details)
            if task_match:
                operation.task_name = task_match.group(1)  # Just use the main task name
                
                # Extract event list if present
                event_match = re.search(r"\[event list=(\d+)\]", op_details)
                if event_match:
                    operation.event_list = int(event_match.group(1))
                    
        elif op_type == "DEALLOC":
            # Extract object reference and status
            obj_match = re.search(r"\[(0x[0-9a-f]+)\] ([\w\.]+@[0-9a-f]+) \[Status:\s+([\w\s]+)\]", op_details)
            if obj_match:
                operation.objects.append(obj_match.group(2))
                operation.status = obj_match.group(3).strip()
                
        elif op_type == "ON_DEVICE_BUFFER" or op_type == "ON_DEVICE":
            # Extract object reference
            obj_match = re.search(r"\[(0x[0-9a-f]+)\] ([\w\.]+@[0-9a-f]+)", op_details)
            if obj_match:
                operation.objects.append(obj_match.group(2))
                
        elif op_type == "BARRIER":
            # Extract event list
            event_match = re.search(r"event-list (\d+)", op_details)
            if event_match:
                operation.event_list = int(event_match.group(1))
                
        return operation
    
    def _process_operation(self, operation: BytecodeOperation, task_graph: TaskGraph) -> None:
        """Process an operation to track objects and tasks"""
        op_type = operation.operation
        
        # Track objects
        for obj_ref in operation.objects:
            # Extract hash and type
            obj_hash = self._extract_hash(obj_ref)
            obj_type = self._extract_type(obj_ref)
            
            if op_type == "ALLOC":
                # Create or update memory object
                if obj_hash not in self.memory_objects:
                    self.memory_objects[obj_hash] = MemoryObject(
                        object_id=obj_hash,
                        object_type=obj_type,
                        size=operation.size,
                        allocated_in_graph=task_graph.graph_id,
                        current_status="Allocated",
                        allocation_op_index=len(task_graph.operations) - 1
                    )
                    task_graph.objects_produced.add(obj_hash)
                
            elif op_type.startswith("TRANSFER"):
                # Track transfer
                if obj_hash in self.memory_objects:
                    self.memory_objects[obj_hash].transfer_history.append(
                        (op_type, task_graph.graph_id, len(task_graph.operations) - 1)
                    )
                    self.memory_objects[obj_hash].current_status = "Transferred"
                    self.memory_objects[obj_hash].used_in_graphs.add(task_graph.graph_id)
                    
                    if op_type.startswith("TRANSFER_HOST_TO_DEVICE"):
                        task_graph.objects_consumed.add(obj_hash)
                    
            elif op_type == "DEALLOC":
                # Update deallocation info
                if obj_hash in self.memory_objects:
                    self.memory_objects[obj_hash].current_status = f"Deallocated ({operation.status})"
                    self.memory_objects[obj_hash].deallocation_op_index = len(task_graph.operations) - 1
                    
                    # If persisted, this object can be used by future graphs
                    if "Persisted" in operation.status:
                        task_graph.objects_produced.add(obj_hash)
                    
            elif op_type == "ON_DEVICE_BUFFER" or op_type == "ON_DEVICE":
                # Object is being reused from a previous graph
                if obj_hash in self.memory_objects:
                    self.memory_objects[obj_hash].used_in_graphs.add(task_graph.graph_id)
                    task_graph.objects_consumed.add(obj_hash)
                    
                    # Find where the object was produced
                    for prev_graph in self.task_graphs:
                        if obj_hash in prev_graph.objects_produced:
                            task_graph.dependencies[prev_graph.graph_id].append(obj_hash)
                else:
                    # Create a new memory object if it doesn't exist
                    self.memory_objects[obj_hash] = MemoryObject(
                        object_id=obj_hash,
                        object_type=obj_type,
                        allocated_in_graph=task_graph.graph_id,
                        current_status="On Device",
                        allocation_op_index=len(task_graph.operations) - 1
                    )
                    
            elif op_type == "LAUNCH" and operation.task_name:
                # Track task
                task_graph.tasks.append(operation.task_name)
                
        # Update bytecode details with formatted object references
        if hasattr(self, 'bytecode_details') and self.bytecode_details:
            last_bc = self.bytecode_details[-1]
            if 'Objects' in last_bc:
                last_bc['Objects'] = ", ".join(self._format_object_ref(obj) for obj in operation.objects)
    
    def _extract_hash(self, obj_ref: str) -> str:
        """Extract hash from object reference"""
        match = re.search(r"@([0-9a-f]+)", obj_ref)
        return match.group(1) if match else obj_ref
    
    def _extract_type(self, obj_ref: str) -> str:
        """Extract meaningful type name from object reference"""
        # Handle format with colon (e.g. rmsnorm:@hash)
        if ':' in obj_ref:
            return obj_ref.split(':')[0]
            
        # Extract the type part before the @ symbol
        type_part = obj_ref.split('@')[0] if '@' in obj_ref else obj_ref
        
        # Look for the last meaningful component in the package path
        components = type_part.split('.')
        
        # Special handling for known Tornado types
        for component in reversed(components):
            # Arrays (ByteArray, IntArray, FloatArray, etc)
            if component.endswith('Array'):
                return component
            
            # Vectors (VectorFloat, VectorInt, etc)
            if component.startswith('Vector'):
                return component
                
            # Matrices (Matrix2DFloat, Matrix3DInt, etc)
            if component.startswith('Matrix'):
                return component
                
            # Tensors (TensorInt32, TensorFP32, etc)
            if component.startswith('Tensor'):
                return component
                
            # KernelContext and other special types
            if component in ['KernelContext', 'TornadoCollectionInterface', 'TornadoMatrixInterface']:
                return component
        
        # If no specific type is found, return the last component
        return components[-1]
    
    def _format_object_ref(self, obj_ref: str) -> str:
        """Format object reference to show only essential information"""
        # Extract hash and type
        obj_hash = self._extract_hash(obj_ref)
        obj_type = self._extract_type(obj_ref)
        return f"{obj_type}@{obj_hash[:8]}"
    
    def _find_object_type(self, obj_hash: str, graph: TaskGraph, dep_graph_id: str) -> str:
        """Helper method to find object type from various sources"""
        # Try memory objects first
        if obj_hash in self.memory_objects:
            obj = self.memory_objects[obj_hash]
            return self._extract_type(obj.object_type)
        
        # Try current graph operations
        for op in graph.operations:
            for obj_ref in op.objects:
                if self._extract_hash(obj_ref) == obj_hash:
                    return self._extract_type(obj_ref)
        
        # Try source graph operations
        source_graph = next((g for g in self.task_graphs if g.graph_id == dep_graph_id), None)
        if source_graph:
            for op in source_graph.operations:
                for obj_ref in op.objects:
                    if self._extract_hash(obj_ref) == obj_hash:
                        return self._extract_type(obj_ref)
        
        return "Unknown"

    def _build_dependencies(self) -> None:
        """Build dependencies between task graphs based on object usage"""
        # Create nodes for each task graph
        for graph in self.task_graphs:
            label = f"{graph.graph_id}\n({len(graph.tasks)} tasks)"
            self.dependency_graph.add_node(graph.graph_id, label=label, 
                                          tasks=', '.join(graph.tasks),
                                          num_operations=len(graph.operations))
        
        # Create edges for dependencies
        for graph in self.task_graphs:
            for dep_graph_id, objects in graph.dependencies.items():
                if objects:
                    # Get object names and types
                    obj_details = []
                    for obj_hash in objects:
                        obj_type = self._find_object_type(obj_hash, graph, dep_graph_id)
                        obj_details.append(f"{obj_type}@{obj_hash[:6]}")
                    
                    # Add edge with all object names
                    edge_label = '\n'.join(sorted(obj_details))
                    self.dependency_graph.add_edge(dep_graph_id, graph.graph_id, label=edge_label)
    
    def dependency_graph_figure(self) -> go.Figure:
        """Task-graph dependency graph as an interactive Plotly figure.

        Nodes are task graphs, edges point from the producing graph to the
        consuming graph; hovering an edge midpoint lists the shared objects.
        """
        graph = self.dependency_graph
        fig = go.Figure()
        if graph.number_of_nodes() == 0:
            fig.update_layout(title="No task-graph dependencies found")
            return fig
        if graph.number_of_nodes() < 500:
            pos = nx.spring_layout(graph, k=2.0, iterations=50, seed=42)
        else:  # spring layout needs SciPy above 500 nodes; keep the dependency set small
            pos = nx.circular_layout(graph)

        edge_x, edge_y, mid_x, mid_y, mid_text = [], [], [], [], []
        for src, dst, data in graph.edges(data=True):
            x0, y0 = pos[src]
            x1, y1 = pos[dst]
            edge_x += [x0, x1, None]
            edge_y += [y0, y1, None]
            mid_x.append((x0 + x1) / 2)
            mid_y.append((y0 + y1) / 2)
            mid_text.append(f"{src} → {dst}<br>" + data.get("label", "").replace("\n", "<br>"))
            fig.add_annotation(x=x1, y=y1, ax=x0, ay=y0, xref="x", yref="y", axref="x", ayref="y",
                               showarrow=True, arrowhead=3, arrowsize=1.5, arrowwidth=1.5,
                               arrowcolor="rgba(150,150,150,0.8)", standoff=14)
        fig.add_trace(go.Scatter(x=edge_x, y=edge_y, mode="lines", hoverinfo="skip",
                                 line=dict(width=1.5, color="rgba(150,150,150,0.6)"), showlegend=False))
        fig.add_trace(go.Scatter(x=mid_x, y=mid_y, mode="markers", hoverinfo="text", hovertext=mid_text,
                                 marker=dict(size=8, color="rgba(150,150,150,0.4)"), showlegend=False))
        nodes = list(graph.nodes(data=True))
        fig.add_trace(go.Scatter(
            x=[pos[n][0] for n, _ in nodes], y=[pos[n][1] for n, _ in nodes],
            mode="markers+text", text=[n for n, _ in nodes], textposition="top center",
            hovertext=[f"<b>{n}</b><br>{d.get('num_operations', 0)} operations<br>tasks: {d.get('tasks', '')}"
                       for n, d in nodes],
            hoverinfo="text", marker=dict(size=22, color="#3b82f6", line=dict(width=2, color="#1e3a8a")),
            showlegend=False))
        fig.update_layout(title="Task Graph Dependencies", xaxis=dict(visible=False),
                          yaxis=dict(visible=False), margin=dict(l=10, r=10, t=50, b=10))
        return fig

    def summary_metrics(self) -> Dict[str, int]:
        """Headline counts. The log has one block of bytecodes per task-graph *execution*: a task
        graph run 5 times is 5 executions of 1 task graph, its task launched 5 times."""
        executions = len(self.task_graphs)
        operations = sum(len(g.operations) for g in self.task_graphs)
        tasks = {t for g in self.task_graphs for t in g.tasks if not t.endswith("_main")}
        return {
            "task graphs": len({g.graph_id for g in self.task_graphs}),
            "executions": executions,
            "tasks": len(tasks),
            "kernel launches": sum(1 for g in self.task_graphs for op in g.operations if op.operation == "LAUNCH"),
            "operations": operations,
            "operations per execution": round(operations / executions) if executions else 0,
            "objects": len(self.memory_objects),
            "dependencies": sum(len(g.dependencies) for g in self.task_graphs),
        }
    
    def visualize_memory_timeline_interactive(self) -> go.Figure:
        """Create an enhanced interactive timeline of memory operations"""
        # Prepare data
        operations = []
        taskgraph_boundaries = []  # Track where each taskgraph starts and ends
        current_index = 0
        
        for i, graph in enumerate(self.task_graphs):
            # Record taskgraph boundary
            start_index = current_index
            
            for j, op in enumerate(graph.operations):
                if op.operation in ["ALLOC", "TRANSFER_HOST_TO_DEVICE_ONCE", "TRANSFER_HOST_TO_DEVICE_ALWAYS", 
                                  "TRANSFER_DEVICE_TO_HOST_ALWAYS", "DEALLOC", "ON_DEVICE", "ON_DEVICE_BUFFER"]:
                    for obj_ref in op.objects:
                        obj_hash = self._extract_hash(obj_ref)
                        if obj_hash in self.memory_objects:
                            obj = self.memory_objects[obj_hash]
                            obj_type = self._extract_type(obj.object_type)
                            display_name = f"{obj_type}@{obj_hash[:8]}"
                        else:
                            # If not in memory_objects, extract type directly from reference
                            obj_type = self._extract_type(obj_ref)
                            display_name = f"{obj_type}@{obj_hash[:8]}"
                            
                        operations.append({
                            "TaskGraph": graph.graph_id,
                            "Operation": op.operation,
                            "Object": display_name,
                            "ObjectType": obj_type,
                            "Size": op.size if hasattr(op, 'size') else 0,
                            "OperationIndex": current_index,
                            "Status": op.status if hasattr(op, 'status') else ""
                        })
                current_index += 1
            
            # Record taskgraph boundary
            taskgraph_boundaries.append({
                'graph_id': graph.graph_id,
                'start': start_index,
                'end': current_index - 1
            })
        
        df = pd.DataFrame(operations)
        if df.empty:
            return go.Figure()
            
        # Sort objects by type and hash to ensure consistent ordering
        if not df.empty:
            df['SortKey'] = df['Object'].apply(lambda x: (x.split('@')[0], x.split('@')[1]))
            df = df.sort_values('SortKey')
            df = df.drop('SortKey', axis=1)
        
        # Create a more sophisticated timeline
        fig = go.Figure()
        
        # Color mapping for operations
        color_map = {
            "ALLOC": "#22c55e",  # Green
            "TRANSFER_HOST_TO_DEVICE_ONCE": "#3b82f6",  # Blue
            "TRANSFER_HOST_TO_DEVICE_ALWAYS": "#1d4ed8",  # Dark blue
            "TRANSFER_DEVICE_TO_HOST_ALWAYS": "#8b5cf6",  # Purple
            "DEALLOC": "#ef4444",  # Red
            "ON_DEVICE": "#f97316",  # Orange
            "ON_DEVICE_BUFFER": "#fb923c"  # Light orange
        }
        
        # Add description of the visualization
        # Add vertical lines for taskgraph boundaries
        timeline_notes = [add_vlines(fig, [(b['start'], b['graph_id']) for b in taskgraph_boundaries],
                                     "dash", "rgba(255, 255, 255, 0.3)", 16, "top", "task-graph")]
        
        # Add traces for each operation type
        for op_type, color in color_map.items():
            df_filtered = df[df["Operation"] == op_type]
            if not df_filtered.empty:
                # Size mapping for markers - make it proportional to data size but with min/max constraints
                size_ref = df_filtered["Size"].max() or 1  # all-zero sizes would divide by zero
                sizes = df_filtered["Size"].apply(lambda x: max(10, min(25, 10 + (x / size_ref) * 15)))  # Increased marker sizes
                
                fig.add_trace(go.Scatter(
                    x=df_filtered["OperationIndex"],
                    y=df_filtered["Object"],
                    mode="markers",
                    marker=dict(
                        color=color, 
                        size=sizes,
                        line=dict(width=1, color='DarkSlateGrey')
                    ),
                    name=op_type,
                    text=df_filtered.apply(
                        lambda row: f"<b>{row['Operation']}</b> in {row['TaskGraph']}<br>"
                                   f"Object: {row['Object']}<br>"
                                   f"Size: {row['Size']:,} bytes" + 
                                   (f"<br>Status: {row['Status']}" if row['Status'] else ""),
                        axis=1
                    ),
                    hoverinfo="text"
                ))
        
        # Update layout
        fig.update_layout(
            title={
                'text': with_notes("Memory Objects Lifecycle", timeline_notes),
                'y':0.95,
                'x':0.5,
                'xanchor': 'center',
                'yanchor': 'top',
                'font': {'size': 30}  # Increased from 28
            },
            xaxis_title={
                'text': "TaskGraph Sequence",
                'font': {'size': 22}  # Increased from 20
            },
            yaxis_title={
                'text': "Memory Objects",
                'font': {'size': 22}  # Increased from 20
            },
            height=600,
            template="plotly_white",
            plot_bgcolor='rgba(0,0,0,0)',
            paper_bgcolor='rgba(0,0,0,0)',
            font=dict(
                color='white',
                size=18  # Increased from 16
            ),
            xaxis=dict(
                gridcolor='rgba(128,128,128,0.2)',
                zerolinecolor='rgba(128,128,128,0.2)',
                showticklabels=True,
                tickmode='array',
                ticktext=[b['graph_id'] for b in taskgraph_boundaries],
                tickvals=[(b['start'] + b['end'])/2 for b in taskgraph_boundaries],
                tickangle=0,
                tickfont=dict(size=18)  # Increased from 16
            ),
            yaxis=dict(
                gridcolor='rgba(128,128,128,0.2)',
                zerolinecolor='rgba(128,128,128,0.2)',
                tickfont=dict(size=18)  # Increased from 16
            ),
            showlegend=True,
            legend=dict(
                yanchor="top",
                y=0.99,
                xanchor="left",
                x=1.05,
                bgcolor='rgba(0,0,0,0)',
                font=dict(size=18)  # Increased from 16
            ),
            hoverlabel=dict(
                font_size=18  # Increased from 16
            )
        )
        
        return fig
    
    def visualize_object_flow(self, selected_object: Optional[str] = None) -> go.Figure:
        """Visualize the flow of a specific object through task graphs"""
        if not selected_object and self.memory_objects:
            # Choose the first object if none specified
            selected_object = next(iter(self.memory_objects.keys()))
            
        if not selected_object or selected_object not in self.memory_objects:
            return go.Figure()
            
        obj = self.memory_objects[selected_object]
        obj_type = self._extract_type(obj.object_type)
        short_id = f"{obj_type}@{obj.object_id[:8]}"
        
        # Prepare data
        events = []
        
        # Add allocation event
        alloc_graph = obj.allocated_in_graph
        events.append({
            "TaskGraph": alloc_graph,
            "Event": "Allocated",
            "Size": obj.size,
            "EventIndex": obj.allocation_op_index,
            "GlobalIndex": sum(len(g.operations) for g in self.task_graphs 
                              if g.graph_id < alloc_graph) + obj.allocation_op_index
        })
        
        # Add transfer events
        for transfer_type, graph_id, op_index in obj.transfer_history:
            global_index = sum(len(g.operations) for g in self.task_graphs 
                              if g.graph_id < graph_id) + op_index
            events.append({
                "TaskGraph": graph_id,
                "Event": transfer_type,
                "Size": obj.size,
                "EventIndex": op_index,
                "GlobalIndex": global_index
            })
        
        # Add deallocation event if present
        if obj.deallocation_op_index >= 0:
            dealloc_graph = None
            for graph in self.task_graphs:
                if obj.object_id in [self._extract_hash(obj_ref) for op in graph.operations 
                                    for obj_ref in op.objects if op.operation == "DEALLOC"]:
                    dealloc_graph = graph.graph_id
                    break
                    
            if dealloc_graph:
                global_index = sum(len(g.operations) for g in self.task_graphs 
                                  if g.graph_id < dealloc_graph) + obj.deallocation_op_index
                events.append({
                    "TaskGraph": dealloc_graph,
                    "Event": f"Deallocated ({obj.current_status})",
                    "Size": obj.size,
                    "EventIndex": obj.deallocation_op_index,
                    "GlobalIndex": global_index
                })
        
        df = pd.DataFrame(events)
        if df.empty:
            return go.Figure()
        
        # Create enhanced flow visualization
        fig = go.Figure()
        
        # Color mapping for events
        color_map = {
            "Allocated": "#22c55e",  # Green
            "TRANSFER_HOST_TO_DEVICE_ONCE": "#3b82f6",  # Blue
            "TRANSFER_HOST_TO_DEVICE_ALWAYS": "#1d4ed8",  # Dark blue
            "TRANSFER_DEVICE_TO_HOST_ALWAYS": "#8b5cf6",  # Purple
        }
        
        # Add line connecting events
        fig.add_trace(go.Scatter(
            x=df["TaskGraph"],
            y=[1] * len(df),
            mode="lines",
            line=dict(color="rgba(255,255,255,0.3)", width=3),
            hoverinfo="none",
            showlegend=False
        ))
        
        # Add markers for each event
        for _, row in df.iterrows():
            event_type = row["Event"]
            if event_type.startswith("Deallocated"):
                color = "#ef4444"  # Red
                symbol = "x"
                size = 20  # Increased marker size
            else:
                color = color_map.get(event_type, "gray")
                symbol = "circle"
                size = 20  # Increased marker size
                
            fig.add_trace(go.Scatter(
                x=[row["TaskGraph"]],
                y=[1],
                mode="markers",
                marker=dict(
                    color=color, 
                    size=size, 
                    symbol=symbol,
                    line=dict(width=2, color='black')  # Increased line width
                ),
                name=event_type,
                text=f"<b>{event_type}</b> in {row['TaskGraph']}<br>Size: {row['Size']:,} bytes",
                hoverinfo="text"
            ))
        
        # Update layout
        fig.update_layout(
            title={
                'text': f"Object Flow: {short_id}",
                'y':0.95,
                'x':0.5,
                'xanchor': 'center',
                'yanchor': 'top',
                'font': {'size': 20}
            },
            xaxis_title="Task Graph",
            xaxis=dict(
                showgrid=True,
                gridcolor='rgba(128,128,128,0.2)',
                tickangle=-45,  # Rotate labels for better readability
                tickfont=dict(size=14),  # Increased tick font size
                tickmode='array',  # Force all task graph names to show
                ticktext=df["TaskGraph"].unique(),
                tickvals=df["TaskGraph"].unique()
            ),
            yaxis=dict(
                showticklabels=False,
                zeroline=False,
                showgrid=False,
                range=[0.5, 1.5]  # Adjusted range for better marker visibility
            ),
            hovermode="closest",
            height=200,  # Reduced height since we only have one line
            width=1200,  # Increased width for better spacing
            template="plotly_white",
            plot_bgcolor='rgba(0,0,0,0)',
            paper_bgcolor='rgba(0,0,0,0)',
            margin=dict(l=50, r=150, t=80, b=120),  # Increased margins, especially bottom and right
            showlegend=True,
            legend=dict(
                yanchor="top",
                y=0.99,
                xanchor="right",
                x=1.1,  # Moved legend further right
                bgcolor='rgba(0,0,0,0)',
                font=dict(size=14)
            ),
            font=dict(
                color='white',
                size=14
            )
        )
        
        return fig
    
    def get_detailed_bytecode_view(self) -> pd.DataFrame:
        """Get a detailed view of all bytecode operations"""
        # Create DataFrame
        df = pd.DataFrame(self.bytecode_details)
        
        # Reorder columns to put TaskName third and Details last
        desired_order = ['TaskGraph', 'Operation', 'TaskName', 'Objects', 'GlobalIndex', 'Details']
        df = df[desired_order]
        return df
    
    def generate_task_summary(self) -> pd.DataFrame:
        """Generate a summary of tasks and memory operations"""
        task_data = []
        
        for graph in self.task_graphs:
            # Base metrics for the graph
            num_allocs = sum(1 for op in graph.operations if op.operation == "ALLOC")
            num_deallocs = sum(1 for op in graph.operations if op.operation == "DEALLOC")
            num_persisted = sum(1 for op in graph.operations 
                               if op.operation == "DEALLOC" and "Persisted" in op.status)
            
            # Calculate total memory allocated/transferred
            mem_allocated = sum(op.size for op in graph.operations if op.operation == "ALLOC")
            mem_transferred = sum(op.size for op in graph.operations 
                                if op.operation.startswith("TRANSFER"))
            
            # Get exact object dependencies with simplified formatting
            dep_details = []
            for dep_graph, obj_hashes in graph.dependencies.items():
                obj_details = []
                for obj_hash in obj_hashes:
                    if obj_hash in self.memory_objects:
                        obj = self.memory_objects[obj_hash]
                        # Format as TYPE@HASH
                        if ':' in obj.object_type:
                            type_name = obj.object_type.split(':')[0]
                        elif '.' in obj.object_type:
                            parts = obj.object_type.split('.')
                            meaningful_parts = [p for p in parts if p not in ['uk', 'ac', 'manchester', 'tornado', 'api', 'types']]
                            type_name = meaningful_parts[-1] if meaningful_parts else obj.object_type
                        else:
                            type_name = obj.object_type
                        obj_details.append(f"{type_name}@{obj_hash}")
                if obj_details:
                    dep_details.append(f"{', '.join(obj_details)}")

            # Track operations per task
            task_operations = defaultdict(list)
            current_task = None
            task_execution_order = []
            
            for op in graph.operations:
                if op.operation == "LAUNCH" and op.task_name:
                    current_task = op.task_name
                    if current_task not in task_execution_order:
                        task_execution_order.append(current_task)
                if current_task:
                    task_operations[current_task].append(op)
                else:
                    # Operations before first task are associated with graph setup
                    task_operations[f"{graph.graph_id}_setup"].append(op)
            
            # If no explicit tasks found, create a default task
            if not task_operations:
                task_operations[f"{graph.graph_id}_main"] = graph.operations
                task_execution_order = [f"{graph.graph_id}_main"]
            elif f"{graph.graph_id}_setup" in task_operations:
                task_execution_order.insert(0, f"{graph.graph_id}_setup")
            
            # Create entries for the graph and its tasks
            # First, add the graph summary
            task_data.append({
                "TaskGraph": graph.graph_id,
                "Task": f"📊 {graph.graph_id} (Total Operations: {len(graph.operations)})",
                "Device": graph.device,
                "Allocations": num_allocs,
                "Deallocations": num_deallocs,
                "PersistedObjects": num_persisted,
                "TotalMemoryAllocated (MB)": f"{mem_allocated/(1024*1024):.2f}",
                "TotalMemoryTransferred (MB)": f"{mem_transferred/(1024*1024):.2f}",
                "Dependencies": "\n".join(dep_details) if dep_details else "None",
                "NumOperations": len(graph.operations)
            })
            
            # Then add each task with its operations
            for task_name in task_execution_order:
                ops = task_operations[task_name]
                op_counts = defaultdict(int)
                for op in ops:
                    op_counts[op.operation] += 1
                
                # Format operation counts
                op_summary = ", ".join(f"{op}: {count}" for op, count in op_counts.items())
                
                task_data.append({
                    "TaskGraph": graph.graph_id,
                    "Task": f"↳ {task_name} ({len(ops)} ops)",
                    "Device": graph.device,
                    "Allocations": sum(1 for op in ops if op.operation == "ALLOC"),
                    "Deallocations": sum(1 for op in ops if op.operation == "DEALLOC"),
                    "PersistedObjects": sum(1 for op in ops if op.operation == "DEALLOC" and "Persisted" in op.status),
                    "TotalMemoryAllocated (MB)": f"{sum(op.size for op in ops if op.operation == 'ALLOC')/(1024*1024):.2f}",
                    "TotalMemoryTransferred (MB)": f"{sum(op.size for op in ops if op.operation.startswith('TRANSFER'))/(1024*1024):.2f}",
                    "Dependencies": op_summary,
                    "NumOperations": len(ops)
                })
        
        # Create DataFrame and ensure it's not empty
        df = pd.DataFrame(task_data)
        if df.empty:
            # Create a dummy row if no data
            df = pd.DataFrame([{
                "TaskGraph": "No Data",
                "Task": "No Tasks Found",
                "Device": "N/A",
                "Allocations": 0,
                "Deallocations": 0,
                "PersistedObjects": 0,
                "TotalMemoryAllocated (MB)": "0.00",
                "TotalMemoryTransferred (MB)": "0.00",
                "Dependencies": "None",
                "NumOperations": 0
            }])
        
        return df
    
    def get_memory_usage_chart(self) -> go.Figure:
        """Generate a chart showing memory usage over time"""
        # Track memory allocations and deallocations over time
        memory_events = []
        task_boundaries = []  # Track task boundaries
        taskgraph_boundaries = []  # Track taskgraph boundaries
        current_index = 0
        
        for i, graph in enumerate(self.task_graphs):
            # Record taskgraph boundary
            taskgraph_boundaries.append({
                'index': current_index,
                'name': graph.graph_id
            })
            
            # Track tasks in this graph
            current_task = None
            for j, op in enumerate(graph.operations):
                if op.operation == "LAUNCH" and op.task_name:
                    current_task = op.task_name
                    task_boundaries.append({
                        'index': current_index + j,
                        'name': op.task_name,
                        'graph': graph.graph_id
                    })
                
                if op.operation == "ALLOC":
                    for obj_ref in op.objects:
                        obj_hash = self._extract_hash(obj_ref)
                        memory_events.append({
                            "GlobalIndex": current_index + j,
                            "TaskGraph": graph.graph_id,
                            "Task": current_task,
                            "Operation": "Allocation",
                            "Size": op.size,
                            "Object": obj_hash
                        })
                        
                elif op.operation == "DEALLOC":
                    for obj_ref in op.objects:
                        obj_hash = self._extract_hash(obj_ref)
                        # Only count as deallocation if actually freed
                        if "Freed" in op.status:
                            memory_events.append({
                                "GlobalIndex": current_index + j,
                                "TaskGraph": graph.graph_id,
                                "Task": current_task,
                                "Operation": "Deallocation",
                                "Size": -1 * self._get_object_size(obj_hash),  # Negative size for deallocation
                                "Object": obj_hash
                            })
            
            current_index += len(graph.operations)
        
        # Convert to DataFrame
        df = pd.DataFrame(memory_events)
        if df.empty:
            fig = go.Figure()
            fig.update_layout(
                title="Memory Usage Over Time (No Data)",
                xaxis_title="Operation Sequence",
                yaxis_title="Memory Usage (bytes)",
            )
            return fig
            
        # Calculate cumulative memory usage
        df = df.sort_values("GlobalIndex")
        df["CumulativeMemory"] = df["Size"].cumsum()
        
        # Create the chart
        fig = go.Figure()
        
        # Add memory usage line
        fig.add_trace(go.Scatter(
            x=df["GlobalIndex"],
            y=df["CumulativeMemory"],
            mode="lines",
            name="Memory Usage",
            line=dict(color="rgba(52, 152, 219, 1)", width=3),
            fill="tozeroy",
            fillcolor="rgba(52, 152, 219, 0.2)"
        ))
        
        # Add markers for allocation events
        allocs = df[df["Operation"] == "Allocation"]
        if not allocs.empty:
            fig.add_trace(go.Scatter(
                x=allocs["GlobalIndex"],
                y=allocs["CumulativeMemory"],
                mode="markers",
                marker=dict(color="green", size=8, symbol="circle"),
                name="Allocations",
                text=allocs.apply(
                    lambda row: f"Allocated {row['Size']:,} bytes<br>Object: {row['Object']}<br>In {row['TaskGraph']}" +
                              (f"<br>Task: {row['Task']}" if row['Task'] else ""),
                    axis=1
                ),
                hoverinfo="text"
            ))
        
        # Add markers for deallocation events
        deallocs = df[df["Operation"] == "Deallocation"]
        if not deallocs.empty:
            fig.add_trace(go.Scatter(
                x=deallocs["GlobalIndex"],
                y=deallocs["CumulativeMemory"],
                mode="markers",
                marker=dict(color="red", size=8, symbol="x"),
                name="Deallocations",
                text=deallocs.apply(
                    lambda row: f"Deallocated {abs(row['Size']):,} bytes<br>Object: {row['Object']}<br>In {row['TaskGraph']}" +
                              (f"<br>Task: {row['Task']}" if row['Task'] else ""),
                    axis=1
                ),
                hoverinfo="text"
            ))
        
        # Add vertical lines for taskgraph boundaries
        usage_notes = [add_vlines(fig, [(b['index'], b['name']) for b in taskgraph_boundaries[1:]],  # Skip first boundary
                                  "dash", "rgba(255, 255, 255, 0.3)", 16, "top", "task-graph")]
        
        # Add vertical lines for task boundaries
        usage_notes.append(add_vlines(fig, [(b['index'], b['name']) for b in task_boundaries],
                                      "dot", "rgba(255, 255, 255, 0.2)", 14, "bottom", "task"))
        
        # Update layout
        fig.update_layout(
            title={
                'text': with_notes("Memory Usage Over Time", usage_notes),
                'y':0.95,
                'x':0.5,
                'xanchor': 'center',
                'yanchor': 'top',
                'font': {'size': 20}  # Increased from 18
            },
            xaxis=dict(
                showticklabels=False,  # Hide operation sequence numbers
                showgrid=True,
                gridcolor='rgba(128,128,128,0.2)',
                zeroline=False
            ),
            yaxis_title={
                'text': "Memory Usage (bytes)",
                'font': {'size': 16}
            },
            hovermode="closest",
            height=400,
            width=600,
            template="plotly_white",
            plot_bgcolor='rgba(0,0,0,0)',
            paper_bgcolor='rgba(0,0,0,0)',
            font=dict(
                color='white',
                size=14
            ),
            showlegend=True,
            legend=dict(
                yanchor="top",
                y=0.99,
                xanchor="right",
                x=1,
                bgcolor='rgba(0,0,0,0)',
                font=dict(size=14)
            )
        )
        
        return fig
    
    def _get_object_size(self, obj_hash: str) -> int:
        """Helper to get object size from hash"""
        if obj_hash in self.memory_objects:
            return self.memory_objects[obj_hash].size
        return 0
    
    def get_object_persistence_chart(self) -> go.Figure:
        """Create a chart showing object persistence patterns"""
        # Group objects by their status
        status_counts = defaultdict(int)
        size_by_status = defaultdict(int)
        
        for obj_hash, obj in self.memory_objects.items():
            status = obj.current_status
            status_counts[status] += 1
            size_by_status[status] += obj.size
        
        # Convert to DataFrames
        count_df = pd.DataFrame({
            "Status": list(status_counts.keys()),
            "Count": list(status_counts.values())
        })
        
        if count_df.empty:
            fig = go.Figure()
            fig.update_layout(
                title="Object Persistence Analysis (No Data)",
                height=400, 
                width=600
            )
            return fig
        
        # Create pie chart
        fig = go.Figure()
        
        fig.add_trace(go.Pie(
            labels=count_df["Status"],
            values=count_df["Count"],
            hole=0.4,
            textinfo="label+percent",
            hoverinfo="label+value+percent"
        ))
        
        # Update layout
        fig.update_layout(
            title={
                'text': "Object Persistence Analysis",
                'y':0.95,
                'x':0.5,
                'xanchor': 'center',
                'yanchor': 'top',
                'font': {'size': 20}  # Increased from 18
            },
            height=400,
            width=600,
            template="plotly_white",
            showlegend=True,
            font=dict(size=18)  # Added global font size
        )
        
        return fig
    
    def get_bytecode_distribution_chart(self) -> go.Figure:
        """Create a chart showing bytecode operation distribution"""
        # Count bytecode operations by type
        op_counts = defaultdict(int)
        for bc in self.bytecode_details:
            op_counts[bc["Operation"]] += 1
        
        # Convert to DataFrame
        df = pd.DataFrame({
            "Operation": list(op_counts.keys()),
            "Count": list(op_counts.values())
        }).sort_values("Count", ascending=False)
        
        if df.empty:
            fig = go.Figure()
            fig.update_layout(
                title="Bytecode Operation Distribution (No Data)",
                height=400, 
                width=600
            )
            return fig
        
        # Create pie chart
        fig = go.Figure()
        
        fig.add_trace(go.Pie(
            labels=df["Operation"],
            values=df["Count"],
            hole=0.4,
            textinfo="label+percent",
            hoverinfo="label+value+percent"
        ))
        
        # Update layout
        fig.update_layout(
            title={
                'text': "Bytecode Operation Distribution",
                'y':0.95,
                'x':0.5,
                'xanchor': 'center',
                'yanchor': 'top',
                'font': {'size': 18}
            },
            height=400,
            width=600,
            template="plotly_white",
            showlegend=False
        )
        
        return fig
