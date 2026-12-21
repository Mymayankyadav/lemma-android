# Canary walk for A49

These device checks are deferred to Mayank’s beta testing. Use a test owner, a different test profile and the existing fictional files in `walk/datasets/`. Keep real account details out of recordings. Record only the app revision, scenario, result and any coarse error code.

## Entry and privacy

1. Turn off `fileIntake`. From Gallery share `share-image.png` to Lemma. Confirm the existing Money choice opens. Share `walk-handout.pdf` and confirm the existing study flow. Check the separate Ask target and a text share.
2. Enable `fileIntake`. Close Lemma and lock it. In Gallery share a screenshot of the fictional image. Choose Lemma once. The sheet should show one Lemma destination beside Ask. No new permission prompt, notification or launcher icon should appear.
3. Check the lock screen and Recents. Both must hide the file name, count and thumbnail. Unlock as the receiving owner. Expect one `Use files in…` selection with one image. The payment and balance choices should be peers.
4. Rotate the device, return from Recents and repeat delivery of the same share intent. Verify that the receiving draft still has one image and one delivery. Switch to a different test owner and confirm no selection or preview transfers.

## Multiple files and return

1. Share `walk-handout.pdf`, `walk-notes.md` and `walk-statement.csv` together. Confirm the source order. Choose Study and check that the statement remains under `Not used here` with a reason. Press Back and verify the same text, selection, cursor and scroll position.
2. Repeat with Money and with a Drive input. Choosing a destination must leave the review or draft open without posting, creating a path or starting a workflow. A local tab appears only on a host that supports it.
3. While the draft is open, share another image. Try both `Add to this draft` and `Start a new one`. Check that opening the picker with `+` and cancelling leaves the current draft unchanged. Pick two files and confirm one handoff announcement.
4. Share six files together. Expect the first five in order and a notice about the omitted file. In a mixed batch include an unsupported file, a file over 50 MB and a revoked provider grant. Confirm the individual messages `Lemma cannot open this type`, `Too large (over 50 MB)` and `Could not read the file — pick again`. Keep the good item usable.
5. Remove an item, cancel the draft and reopen. The removed references must be unusable. Repeat after process death. If Android lost the grant, expect `Pick again` without a stale preview.
6. Repeat the lock, picker and return steps in day and night modes at 200% text with TalkBack. For each chip verify the name, type, size and remove action. For two ready files expect one `2 files ready` announcement.
