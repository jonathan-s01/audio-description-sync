# Build and run AD Lab on the iPhone.
# Put your settings in a git-ignored local.mk:
#   TEAM = <signing team id>
#   DEVICE = <iPhone UDID>   (find it with: xcrun devicectl list devices)
#   BUNDLE_ID = <an ID of your own>   (only if signing says com.andadapt.adlab isn't available to your team)
-include local.mk
# A failed xcodebuild must stop the install (xcbeautify alone always exits 0): hence pipefail below, set in
# the command itself because macOS's make (3.81) ignores .SHELLFLAGS.
SHELL = /bin/bash
# Which show's results folder `make results` copies into (the app currently bundles South Park).
SHOW ?= south-park-s28
BUNDLE_ID ?= com.andadapt.adlab
APP = build/Build/Products/Release-iphoneos/ADLab.app

.PHONY: project build install run results narration check-device check-team
check-device:
	@test -n "$(DEVICE)" || { echo "Set DEVICE = <your iPhone's UDID> in local.mk (find it with: xcrun devicectl list devices)"; exit 1; }
check-team:
	@test -n "$(TEAM)" || { echo "Set TEAM = <your signing team id> in local.mk"; exit 1; }
project:
	mkdir -p LocalResources
	xcodegen generate
build: check-device check-team project
	set -o pipefail; xcodebuild -project ADLab.xcodeproj -scheme ADLab -configuration Release \
	  -destination id=$(DEVICE) -derivedDataPath build -allowProvisioningUpdates \
	  DEVELOPMENT_TEAM=$(TEAM) PRODUCT_BUNDLE_IDENTIFIER=$(BUNDLE_ID) build | xcbeautify
install: check-device build
	xcrun devicectl device install app --device $(DEVICE) $(APP)
run: check-device
	xcrun devicectl device process launch --device $(DEVICE) --terminate-existing $(BUNDLE_ID) -- -autorun $(TESTS)
results: check-device
	mkdir -p results/$(SHOW)
	for f in results.txt results.json labels.json tuning_items.json tuning_answers.json sync_log.json sync_diag.json sync_mic.wav vault_signin.json $(foreach e,E01 E02 E03 E04 E05,$(e)_pipeline.json $(e)_voice.json); do \
	  xcrun devicectl device copy from --device $(DEVICE) --domain-type appDataContainer \
	  --domain-identifier $(BUNDLE_ID) --source Documents/$$f --destination results/$(SHOW)/$$f || true; done

# Copy the Mac pipeline's final narration decisions into the app (Sync tab plays these).
narration:
	mkdir -p Narration
	cp ../../output/$(SHOW)/mac/E*_voice.json Narration/
	@echo "$$(ls Narration/*_voice.json | wc -l) episodes of narration timings in Narration/"
