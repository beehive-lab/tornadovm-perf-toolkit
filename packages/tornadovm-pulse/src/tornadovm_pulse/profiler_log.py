# SPDX-License-Identifier: Apache-2.0
"""Reading TornadoVM profiler logs (JSON objects, one per task-graph execution) and their statistics."""
import json
import numpy as np
import sys
from collections import defaultdict


def parse_json_text(content):
    """
    Parse profiler output text: JSON objects one after another, with or without blank lines
    between them (``--dumpProfiler`` writes blank lines; other writers do not). Trailing commas
    are tolerated. Returns a list of parsed objects.
    """
    content = fix_json_format(content.replace('\r\n', '\n'))
    decoder = json.JSONDecoder()
    parsed_data, idx, n = [], 0, len(content)
    while idx < n:
        while idx < n and content[idx] not in '{[':
            idx += 1  # whitespace or stray text between objects
        if idx >= n:
            break
        try:
            data, end = decoder.raw_decode(content, idx)
        except json.JSONDecodeError as e:
            print(f"Error parsing JSON block: {e}", file=sys.stderr)
            nxt = content.find('\n{', idx + 1)  # skip to the next object
            if nxt < 0:
                break
            idx = nxt + 1
            continue
        if isinstance(data, dict):
            parsed_data.append(data)
        idx = end
    return parsed_data

def fix_json_format(json_str):
    """
    Fix common JSON format issues like trailing commas.
    """
    # Replace trailing commas before closing brackets
    json_str = json_str.replace(',\n}', '\n}')
    json_str = json_str.replace(',\n]', '\n]')
    json_str = json_str.replace(',}', '}')
    json_str = json_str.replace(',]', ']')

    return json_str

def extract_metrics(data_objects):
    """
    Extract and organize metrics by task graph type.
    Returns a nested dictionary structure.
    """
    # First level: task graph type (e.g., "layer", "updX")
    # Second level: instance index
    # Third level: metric name and value
    metrics_by_type = defaultdict(list)

    for obj in data_objects:
        for graph_type, metrics in obj.items():
            # Create a copy of metrics to avoid modifying the original
            metrics_copy = {}

            # Extract top-level metrics
            for key, value in metrics.items():
                if not isinstance(value, dict):
                    try:
                        # Convert string numbers to float if possible
                        metrics_copy[key] = float(value)
                    except (ValueError, TypeError):
                        metrics_copy[key] = value

            # Extract task-specific metrics
            tasks = {}
            for key, value in metrics.items():
                if isinstance(value, dict):
                    task_name = key
                    task_metrics = {}

                    for task_key, task_value in value.items():
                        if task_key not in ["BACKEND", "METHOD", "DEVICE_ID", "DEVICE"]:
                            try:
                                task_metrics[task_key] = float(task_value)
                            except (ValueError, TypeError):
                                task_metrics[task_key] = task_value

                    # Also store method and device info
                    if "METHOD" in value:
                        task_metrics["METHOD"] = value["METHOD"]
                    if "DEVICE" in value:
                        task_metrics["DEVICE"] = value["DEVICE"]

                    tasks[task_name] = task_metrics

            metrics_copy["tasks"] = tasks
            metrics_by_type[graph_type].append(metrics_copy)

    return metrics_by_type

def calculate_statistics(values):
    """
    Calculate statistical metrics for a list of values.
    """
    if not values:
        return {
            "count": 0,
            "mean": float('nan'),
            "geomean": float('nan'),
            "median": float('nan'),
            "std": float('nan'),
            "min": float('nan'),
            "max": float('nan'),
            "cv": float('nan')
        }

    try:
        values = np.array(values, dtype=float)

        # Basic statistics
        count = len(values)
        mean = np.mean(values)
        median = np.median(values)
        std = np.std(values)
        min_val = np.min(values)
        max_val = np.max(values)

        # Coefficient of variation
        cv = (std / mean) * 100 if mean != 0 else float('nan')

        # Geometric mean (handling zeros and negative values)
        geomean_values = values.copy()
        if np.any(geomean_values <= 0):
            # For geometric mean, replace zeros/negatives with NaN
            geomean_values[geomean_values <= 0] = np.nan

        if np.all(np.isnan(geomean_values)):
            geomean = float('nan')
        else:
            geomean = np.exp(np.nanmean(np.log(geomean_values)))

        return {
            "count": count,
            "mean": mean,
            "geomean": geomean,
            "median": median,
            "std": std,
            "min": min_val,
            "max": max_val,
            "cv": cv
        }
    except Exception:
        return {
            "count": len(values) if isinstance(values, list) else 0,
            "mean": float('nan'),
            "geomean": float('nan'),
            "median": float('nan'),
            "std": float('nan'),
            "min": float('nan'),
            "max": float('nan'),
            "cv": float('nan')
        }

def analyze_metrics(metrics_by_type):
    """
    Calculate statistics for each metric across all instances of each task graph type.
    """
    results = {}

    for graph_type, instances in metrics_by_type.items():
        graph_results = {
            "overall": {},
            "tasks": {}
        }

        # Collect all values for each top-level metric
        all_metrics = defaultdict(list)
        for instance in instances:
            for key, value in instance.items():
                if key != "tasks" and isinstance(value, (int, float)):
                    all_metrics[key].append(value)

        # Calculate statistics for each top-level metric
        for metric, values in all_metrics.items():
            graph_results["overall"][metric] = calculate_statistics(values)

        # First collect task names and initialize the structure
        task_metrics = defaultdict(lambda: defaultdict(list))

        # Collect all values for each task and metric
        for instance in instances:
            for task_name, task_data in instance.get("tasks", {}).items():
                for metric, value in task_data.items():
                    if isinstance(value, (int, float)):
                        task_metrics[task_name][metric].append(value)
                    # Save non-numeric metadata
                    elif metric in ["METHOD", "DEVICE"] and task_name not in graph_results["tasks"]:
                        if task_name not in graph_results["tasks"]:
                            graph_results["tasks"][task_name] = {}
                        graph_results["tasks"][task_name][metric] = value

        # Now calculate statistics for each task metric
        for task_name, metrics in task_metrics.items():
            if task_name not in graph_results["tasks"]:
                graph_results["tasks"][task_name] = {}

            for metric, values in metrics.items():
                graph_results["tasks"][task_name][metric] = calculate_statistics(values)

        results[graph_type] = graph_results

    return results


CSV_COLUMNS = ['Task Graph', 'Task', 'Metric', 'Count', 'Mean', 'GeoMean', 'Median', 'CV(%)', 'Min', 'Max']


def result_rows(results):
    """
    Yield one row per (task graph, task, metric) in ``CSV_COLUMNS`` order.
    """
    for graph_type, graph_results in results.items():
        # Write overall metrics
        for metric, stats in graph_results["overall"].items():
            yield ([
                graph_type,
                'OVERALL',
                metric,
                stats["count"],
                stats["mean"],
                stats["geomean"],
                stats["median"],
                stats["cv"],
                stats["min"],
                stats["max"]
            ])

        # Write task metrics
        for task_name, task_metrics in graph_results["tasks"].items():
            for metric, stats in task_metrics.items():
                if isinstance(stats, dict) and "mean" in stats:
                    yield ([
                        graph_type,
                        task_name,
                        metric,
                        stats["count"],
                        stats["mean"],
                        stats["geomean"],
                        stats["median"],
                        stats["cv"],
                        stats["min"],
                        stats["max"]
                    ])


