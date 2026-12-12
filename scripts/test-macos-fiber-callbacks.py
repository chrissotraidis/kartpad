#!/usr/bin/env python3
"""Run the register handoff regression against a built macOS PadMint Ninja tree."""
import argparse
from pathlib import Path
import shlex
import subprocess
import tempfile


def command(build, target):
    output = subprocess.check_output(["ninja", "-C", build, "-t", "commands", target], text=True)
    return shlex.split(output.splitlines()[-1])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("build", type=Path, help="macos-build directory containing KartPadDual")
    build = parser.parse_args().build.resolve()
    source = Path(__file__).resolve().parents[1] / "tests/native/guest_fiber_callbacks.cpp"
    # Reuse the player's compile flags, linked runtime and real host-context backend.
    # The separate test entry point leaves the player's executable and its objects intact.
    link = command(build, "KartPadDual")
    compiler = next(i for i, arg in enumerate(link) if Path(arg).name in ("clang++", "c++"))
    link = link[compiler:]
    if "&&" in link:
        link = link[:link.index("&&")]
    runtime_object = next(arg for arg in link if arg.startswith("CMakeFiles/mkw_runtime_common.dir/") and arg.endswith(".cxx.o"))
    compile_test = command(build, runtime_object)
    with tempfile.TemporaryDirectory() as location:
        obj = str(Path(location) / "guest_fiber_callbacks.o")
        executable = str(Path(location) / "guest_fiber_callbacks")
        compile_test[compile_test.index("-c") + 1] = str(source)
        compile_test[compile_test.index("-o") + 1] = obj
        compile_test[compile_test.index("-MF") + 1] = obj + ".d"
        subprocess.run(compile_test, cwd=build, check=True)
        link[link.index("-o") + 1] = executable
        link[1:1] = ["-Wl,-e,_kartpad_fiber_test_main", obj]
        subprocess.run(link, cwd=build, check=True)
        subprocess.run([executable], check=True)


if __name__ == "__main__":
    main()
