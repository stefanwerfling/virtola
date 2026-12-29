"""Templates' scripts (templates/, tools/templates/make-catalog.py)."""

import importlib.util
import os
import subprocess
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
TEMPLATES = os.path.join(ROOT, "templates")


def load_tool():
    spec = importlib.util.spec_from_file_location(
        "make_catalog", os.path.join(ROOT, "tools", "templates", "make-catalog.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


tool = load_tool()


class TemplatesTest(unittest.TestCase):
    def test_built_in_template_is_built_from_its_source(self):
        with open(tool.BUILTIN_TARGET) as f:
            self.assertEqual(f.read(), tool.builtin_script(TEMPLATES),
                             "run tools/templates/make-catalog.py --builtin")

    def test_every_template_is_valid_shell(self):
        scripts = {"mint": tool.builtin_script(TEMPLATES)}
        for name in os.listdir(TEMPLATES):
            if os.path.isfile(os.path.join(TEMPLATES, name, "template.json")):
                tool.load(os.path.join(TEMPLATES, name))
                scripts[name] = tool.assemble(TEMPLATES, name + "/provision.sh")
        self.assertIn("debian-minimal", scripts)
        for name, script in scripts.items():
            with self.subTest(name):
                self.assertFalse([l for l in script.splitlines() if l.startswith("#virtola-include")])
                r = subprocess.run(["sh", "-n"], input=script, text=True, capture_output=True)
                self.assertEqual(r.returncode, 0, r.stderr)
                self.assertIn("virtola_boot_script <<", script)

    def test_includes_stay_in_the_templates_folder(self):
        with tempfile.TemporaryDirectory() as d:
            os.makedirs(os.path.join(d, "t"))
            for line in ("#virtola-include ../secret", "#virtola-include /etc/passwd",
                         "#virtola-include t/provision.sh", "#virtola-include missing.sh"):
                with self.subTest(line):
                    with open(os.path.join(d, "t", "provision.sh"), "w") as f:
                        f.write("#!/bin/sh\n" + line + "\n")
                    with self.assertRaises(SystemExit):
                        tool.assemble(d, "t/provision.sh")


if __name__ == "__main__":
    unittest.main()
