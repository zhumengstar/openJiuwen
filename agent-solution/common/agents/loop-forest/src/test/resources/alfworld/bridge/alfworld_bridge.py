#!/usr/bin/env python3
"""ALFWorld stdio bridge for the Java suite (RevisitBench campaign).

Protocol (line-delimited JSON on stdin/stdout):
  {"cmd":"list"}                      -> {"games":["/abs/game.tw-pddl", ...]}
  {"cmd":"reset","i":<idx>}           -> {"obs":str,"game":name}
  {"cmd":"step","action":"go to X"}   -> {"obs":str,"done":bool,"won":bool}
  {"cmd":"admissible"}                -> {"actions":[str,...]}

The eval split directory may contain only the preregistered game files
(symlink staging) so both signature cells see identical tasks.
"""
import contextlib
import ctypes
import json
import logging
import os
import signal
import sys

# v5: kill self when parent JVM dies — stdout reader gone should yield
# EPIPE, but fd inherited by sh/maven holders blocks it (9.5h livelock).
try:
    ctypes.CDLL("libc.so.6").prctl(1, signal.SIGTERM)
except OSError as prctl_err:
    logging.getLogger("alfworld_bridge").warning(
        "prctl failed: %s", prctl_err)

import yaml

# Streams (contract, P0 fix 2026-09-23): protocol JSON goes to stdout's
# binary surface (sys.stdout.buffer) — the Java side reads stdout only
# (AlfworldBridge wraps proc.getInputStream()). Binary surface follows the
# parity_canon_keys.py precedent: text-surface writes are log-shaped to
# the G.LOG.02 scanner. Diagnostics go to stderr via logging. Banner noise
# is redirected to stderr during env construction.
LOG = logging.getLogger("alfworld_bridge")
LOG.addHandler(logging.StreamHandler(sys.stderr))
LOG.setLevel(logging.INFO)


def make_env(game_dir):
    """Build AlfredTWEnv from bridge_config.yaml with logic dir override."""
    from alfworld.agents.environment.alfred_tw_env import AlfredTWEnv
    cfg_path = os.path.join(os.path.dirname(
        os.path.abspath(__file__)), "bridge_config.yaml")
    with open(cfg_path) as config_file:
        config = yaml.safe_load(config_file)
    logic_dir = os.environ.get(
        "ALFWORLD_LOGIC_DIR",
        os.path.expanduser("~/.cache/alfworld/logic"))
    config["logic"]["domain"] = os.path.join(logic_dir, "alfred.pddl")
    config["logic"]["grammar"] = os.path.join(logic_dir, "alfred.twl2")
    config["dataset"]["data_path"] = game_dir
    config["dataset"]["eval_id_data_path"] = game_dir
    return AlfredTWEnv(config, train_eval="eval_in_distribution")


def is_initial(obs):
    """Check if observation is a game-start (task line or welcome header)."""
    return "Your task is to:" in obs or "Welcome to TextWorld" in obs


def main():
    """Serve the JSON protocol loop on stdin/stdout."""
    game_dir = sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser(
        "~/.alfworld/data/valid_seen")
    # Contract: stdout carries only JSON protocol lines. Env construction
    # banners go to stderr (Java side expects first stdout line = JSON).
    with contextlib.redirect_stdout(sys.stderr):
        env = make_env(game_dir)
        # v3: sort game_files for deterministic reset cycling order.
        if hasattr(env, "game_files") and env.game_files:
            env.game_files.sort(key=str)
        handler = env.init_env(1)
        games = [str(game) for game in getattr(env, "game_files", [])]
    sys.stdout.buffer.write(
        (json.dumps({"games": games}) + "\n").encode("utf-8"))
    sys.stdout.flush()

    games_started = 0

    def first(item):
        """Unwrap batch dimension (batch size 1)."""
        return item[0] if isinstance(item, (list, tuple)) else item

    def game_label():
        """Return current game path for pairing audit."""
        if games_started > 0 and games:
            return games[(games_started - 1) % len(games)]
        return "?"

    for line in sys.stdin:
        # Per-request echo must stay DEBUG: stderr is never drained by the
        # Java side (64KB pipe budget) — INFO-level per-request writes
        # stall the protocol after ~300 requests worst-case / >1k typical
        # (2026-09-23 live incident). The Java side logs every tool call
        # (name + args), so no forensic loss.
        LOG.debug("[bridge-req] %s", line.strip()[:200])
        try:
            req = json.loads(line)
        except json.JSONDecodeError:
            sys.stdout.buffer.write((json.dumps(
                {"error": "bad json", "head": line.strip()[:60]})
                + "\n").encode("utf-8"))
            sys.stdout.flush()
            continue
        cmd = req.get("cmd")
        if cmd == "list":
            # v4: historical Java handshake may send list; idempotent.
            sys.stdout.buffer.write(
                (json.dumps({"games": games}) + "\n").encode("utf-8"))
        elif cmd == "reset":
            # v3: reset may return stale tail obs if previous game ended
            # non-done. Alternate reset/step until initial obs appears.
            obs = str(first(handler.reset()[0]))
            for _ in range(3):
                if is_initial(obs):
                    break
                # v4: force-finish by stepping "look" until done (bounded).
                for _ in range(60):
                    try:
                        step_obs = handler.step(["look"])
                    except Exception as step_err:
                        LOG.warning("step failed: %s", step_err)
                        break
                    if str(first(step_obs[2])).lower() == "true":
                        break
                obs = str(first(handler.reset()[0]))
            if is_initial(obs):
                games_started += 1
            sys.stdout.buffer.write((json.dumps({
                "obs": obs,
                "initial": is_initial(obs),
                "game": game_label(),
                "games_started": games_started,
            }) + "\n").encode("utf-8"))
        elif cmd == "step":
            obs, _scores, dones, infos = handler.step([req["action"]])
            won = infos.get("won")
            sys.stdout.buffer.write((json.dumps({
                "obs": str(first(obs)),
                "done": bool(first(dones)),
                "won": bool(first(won)) if won is not None else False,
            }) + "\n").encode("utf-8"))
        elif cmd == "admissible":
            try:
                acts = handler.get_admissible_commands()
            except AttributeError:
                acts = []
            sys.stdout.buffer.write((json.dumps(
                {"actions": [str(act) for act in (first(acts) or [])]})
                + "\n").encode("utf-8"))
        else:
            sys.stdout.buffer.write((json.dumps(
                {"error": "unknown cmd", "keys": sorted(req.keys())})
                + "\n").encode("utf-8"))
        sys.stdout.flush()


if __name__ == "__main__":
    main()
