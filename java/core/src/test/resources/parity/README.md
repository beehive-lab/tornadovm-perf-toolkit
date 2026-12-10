# Frozen parity fixtures

These expected results were written by the Python edition, which was retired after `868faff`
(pull request #6). They are now golden data: the Java tests compare against them, and nothing
regenerates them. When behaviour changes on purpose, edit the expected values by hand (or write
them from the Java edition) in the same commit as the change, and say why in its message.

The generators (`java/tools/make_*_parity.py`) and the Python edition they ran are in the history
at `868faff` if a fixture's origin needs checking.
