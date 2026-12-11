.PHONY: help check test-unit test-immunity docs-check build-app

help:
	@echo "Targets: check, test-unit, test-immunity, docs-check, build-app"

check: test-unit test-immunity docs-check

test-unit:
	python3 -m unittest discover -s tests -p "test_*.py" -v

test-immunity:
	@python3 -c 'from pathlib import Path; gi = Path(".gitignore").read_text(); req = ["/.envs/", "*.jks", "out/", "boot-switcher/Magisk/", "*.img", "*.cpio", "*.lz4"]; miss = [r for r in req if r not in gi]; assert not miss, miss; print("test-immunity OK")'

docs-check:
	@python3 -c 'from pathlib import Path; req = ["README.md", "README.en.md", "LICENSE", "NOTICE", "SECURITY.md", "CONTRIBUTING.md", "CHANGELOG.md", "ROADMAP.md", "CODE_OF_CONDUCT.md", "Makefile", "docs/INDEX.md", "docs/DESIGN.md", "docs/FLASH_RUNBOOK.md", "docs/assets/architecture-overview.svg", "boot-switcher/patches/dual-init-magisk-fork.patch", "app/AndroidManifest.xml"]; miss = [f for f in req if not Path(f).is_file()]; assert not miss, miss; print("docs-check OK")'

build-app:
	./app/build.sh
