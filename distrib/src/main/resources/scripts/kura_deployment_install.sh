#!/bin/bash
#
# Copyright (c) 2026 YOFC IOT and others
#
# This program and the accompanying materials are made
# available under the terms of the Eclipse Public License 2.0
# which is available at https://www.eclipse.org/legal/epl-2.0/
#
# SPDX-License-Identifier: EPL-2.0
#
# Contributors:
#  YOFC IOT
#

set -euo pipefail

STATUS=$1
BASE_DIR=$2
KURA_SYMLINK=$3

[ "${STATUS}" = install ] || exit 1
source "$(dirname -- "$(readlink -f -- "$0")")/sibling_registry.sh"
update_sibling_registry install deployment "${BASE_DIR}" "${KURA_SYMLINK}"

echo "Kura deployment addon install completed."
