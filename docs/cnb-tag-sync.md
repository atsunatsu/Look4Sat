# CNB release tag synchronization

The official release job calls **Mirror signed Look4Sat release to CNB**. The same workflow
can be dispatched from **main** to backfill an already published release. For 24.0 use
`v4.4.8-ba7opf.24.0`; do not rebuild or re-sign the APK.

In GitHub repository Actions secrets, keep `CNB_RELEASE_TOKEN` restricted to release
operations. For automatic creation of missing tags, add a separate `CNB_GIT_WRITE_TOKEN`
with `repo-code:rw` restricted to the CNB mirror, authorized to create official release
tags. Do not disable tag protection. Configure/rotate the token in settings, never in
a workflow file or run input. See [CNB deployment tokens](https://docs.cnb.cool/zh/guide/deploy-key.html).

Only the exact official release tag whose commit matches the verified GitHub APK build
metadata can be created. Existing matching tags need no Git credential. Conflicting
tags stop the run for human review; no branches, unrelated tags or existing assets
are overwritten. After publication the workflow checks the anonymously downloaded bytes.
