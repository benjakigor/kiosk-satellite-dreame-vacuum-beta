# Notes for working on this repository

This is the **beta / development copy** of Dreame Vacuum Card. The released plugin lives in
`benjakigor/kiosk-satellite-dreame-vacuum` and must not be changed until the owner says so.

What differs from the release, so the two install side by side on one kiosk:

- plugin id `dreame-vacuum-beta`, name "Dreame Vacuum Card Beta", card name "Dreame Vacuum Beta"
- card key `vacuum-beta` (the release uses `vacuum`)
- Java package and entry class `io.github.benjakigor.dreamevacuumbeta` (the release uses `...dreamevacuum`)
- `ks://plugin/dreame-vacuum-beta/...` command links, CI artifact `dreame-vacuum-beta-ci`
- README says this is a beta and is not submitted to Community Plugins

Keep these when porting changes between the repositories. Using the release's package or card key made Kiosk Satellite
refuse the install ("already installed").

Workflow: edit `tools/gen.py` (it writes the card JSON and the manifest), run `python3 tools/gen.py .` and
`python3 tools/test.py`, push to `main`; CI releases when the manifest version is new.
Nothing sensitive goes in this public repository: no tokens, addresses or credentials.
