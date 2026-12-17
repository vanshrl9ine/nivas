#!/usr/bin/env python3
"""Start all three vendor stubs in one process: Razorpay :9109, SMS :9119, GA Measurement Protocol :9129.

    python3 scripts/stubs/all_stubs.py [--host ADDR] [--log-dir DIR]

Each keeps its own port, modes and /__ controls (see the stub's own docstring). Ctrl-C stops all three.
"""

from __future__ import annotations

import argparse
import sys
import threading
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))

import _stubcore as core  # noqa: E402
import ga_mp_stub  # noqa: E402
import razorpay_stub  # noqa: E402
import sms_stub  # noqa: E402


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default=core.default_host(),
                    help="bind address (default $NIVAS_STUB_HOST, else 127.0.0.1); see the README before changing")
    ap.add_argument("--log-dir")
    args = ap.parse_args(argv)
    core.warn_if_exposed(args.host)
    servers = [m.serve(args.host, m.PORT, args.log_dir) for m in (razorpay_stub, sms_stub, ga_mp_stub)]
    for srv, st in servers:
        core.start_in_thread(srv)
        st.log(f"started on {args.host}:{srv.server_address[1]}")
        print(f"{st.name} stub on http://{args.host}:{srv.server_address[1]}; log {st.log_path}", flush=True)
    try:
        threading.Event().wait()
    except KeyboardInterrupt:
        pass
    finally:
        for srv, st in servers:
            st.log("stopped")
            srv.shutdown()
            srv.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
