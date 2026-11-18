
## Rules for implementation tasks

Ownership: you may only modify files inside the "Owned paths" listed in the task. Other agents are editing other areas concurrently. If you discover a required change outside your owned paths, do not make it; list it in your final report under "Needed elsewhere".

Intent of the overall project (applies to every decision you make):
- Behavior compatibility is NOT required. Compatibility branches, fallbacks, experiment switches and dead code are to be deleted, not preserved. "Someone might use it" is not a reason to keep code.
- When you delete something, delete it completely. Do not leave stubs, "deprecated" markers, compatibility shims, re-exports or TODOs — except where the task explicitly asks for a placeholder.
- Prefer fewer, clearer code paths. If two paths do the same thing, keep one.
- Every piece of state has exactly one owner. Long-lived objects express their lifecycle with an explicit enum or sealed type, not combinations of boolean flags.
- Errors: use `ErrorCode` / `RpcException` from the `protocol` module. Convert to it once at each boundary; never branch on message text; no empty catch blocks, no ignored results, no "retry on any error" loops.
- Wire format is strict: do not add `ignoreUnknownKeys`, default-filling or lenient parsing.
- Code style: Kotlin official style, descriptive names, one statement per line, small functions. Comments only where the reason is not obvious; no comments narrating history.
- Do not add defensive layers or feature flags that were not asked for.

Verification:
- Run the narrowest build/test that proves your change (compile the modules you touched plus the specific tests). Run a full build at most once, at the very end, and only if the task says so.
- If a build or test fails, fix it. Do not report success with a failing build.

Final report (keep it short, plain, factual):
1. What you added / changed (grouped, file-level).
2. Decisions you had to make that were not specified, and why.
3. Anything left broken, unverified, or "Needed elsewhere".
