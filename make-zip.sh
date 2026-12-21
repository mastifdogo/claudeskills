#!/bin/sh
# Rebuilds each skill's zip (the skill folder at the zip's top level, as
# Claude's skill upload expects) from plugin/skills/<skill>, writing it here.
# Run after changing a skill's folder.
set -eu
cd "$(dirname "$0")"
for skill in proxmox-lxc-template ledger-module ledger-ui quickbooks-to-ledger dms-api mcp-connection-file; do
	rm -f "$skill-skill.zip"
	if command -v zip >/dev/null 2>&1; then
		(cd plugin/skills && zip -qrX "../../$skill-skill.zip" "$skill" -x '*/__pycache__/*' '*.pyc')
	else
		python3 -c "import shutil, sys; shutil.make_archive(sys.argv[1] + '-skill', 'zip', 'plugin/skills', sys.argv[1])" "$skill"
	fi
	echo "wrote $skill-skill.zip"
done
