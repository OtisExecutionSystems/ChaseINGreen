# Unified Admin • P0 review

[GitHub coordination and device evidence](https://github.com/OtisExecutionSystems/ChaseINGreen/issues/4) · Founder approval pending

This is the shared Admin matrix for MACBOOK and RAZER. Update this file when either implementation changes. Preserve the two private iOS references locally. Only synthetic records or fully concealed captures may appear in reports. Source review covers Apple 1a395e66 and Android 5d9c871c. A present control still needs a device test.

| Workflow | iPhone, iPad and macOS | Android | Gate |
|---|---|---|---|
| Admin | Gold Pending Actions entry, Overview, Brokers, Trading Operations, Learning and System | Same groups and enrollment review | Verify queue count, unavailable state and refresh without approving requests |
| Users | Nine tiles, Activity & sources, compact cards, 30 at a time. Mac also offers Table view | Nine tiles, sources, compact cards, 30 at a time | Compare against private references at default and larger text sizes |
| Directory | Search includes tester group. Filter, sort by name, newest, last activity or membership | Same four sorts and group search | Check empty state, loading more, row selection and Back with search and scroll retained |
| Customer detail | Alias, tester group, version, notes, access history, review, changed fields only and explicit clears | Editor, history and review inside customer details | Cancel with zero writes. Verify authorized save and reload using a dedicated test identity only |
| Access | Existing overrides preserved. Automatic and Admin are selectable. Self and unknown identity cannot edit access | Automatic and Admin only. Existing overrides preserved. Self and unknown identity locked. Administrator Secret flag protected | Verify server-side denials and allowed save on designated test identities. Keep billing separate |
| Observation | Auto Trader → Configure observations. Enable and set priorities. Read back IDs, priorities and selection after save | Auto Trader preferences, move up and read back | Verify stale revision, mismatch and failure. Never retry a write automatically |
| Monitoring | Auto Trader → Select monitoring account reuses Broker Room owner registry and session generation | Scoped registry selector with retained evidence | Verify isolation across accounts, real/demo and sign-out. No start or execution action |
| OES Scanner | Internal research route and account-specific review. Discover retains its separate gate | Research and selected account review | Verify entitlement denial, stale evidence and return to the same workspace |
| Trade Home | Positions & performance holds account picker, open counts, P/L, trade alerts and positions | Positions & performance is separate | Inspect signed-in home and both Back paths without exposing personal data |
| Service boundary | Existing backend and signing unchanged | Existing service contract | No execution enablement, service deployment or customer mutation for this review |

Apple uses shared SwiftUI across phone, tablet and desktop. iPad hardware and web workflows remain unverified. No web changes in this machine assignment. RAZER owns the Moto G Play evidence and Google Play decisions. Neither machine should replace the other's implementation.

## Evidence

- Apple model and structure tests recorded 543 passes, three skips and zero failures. The optional retained decision excerpt, provider capture and venue replay were unavailable.
- The ten changed Apple source files passed macOS and iOS SDK type checks. The side-by-side Mac preview uses synthetic accounts with network tasks removed from the preview harness.
- Collect signed revision, device, navigation and privacy results for each platform in issue #4. Keep physical screenshots separate from previews. Use no real customer data, account references, balances, tokens or device identifiers.
- Keep P0 open until the founder reviews the combined evidence and approves.

### Physical review at Apple 1a395e66

| Device | Observed | Still open |
|---|---|---|
| MacBook | Signed Debug build launched with an existing session. Trade Home linked to Positions & performance and OES Scanner. P/L and the account picker appeared inside Positions. Back returned to Trade Home. Admin showed all five groups. Pending Actions opened. Users accepted a no-match search, retained it after Back and re-entry, filtered by Free, accepted Newest sort and opened compact cards. Activity & sources and access history expanded. An empty history was distinguished from a failed read. | Verify ordering against controlled fixtures, an authorized edit and preference round trip, account switching, both workspace Back paths and accessibility at larger text sizes. |
| MacBook monitoring | Auto Trader displayed locked execution and disabled new risk. Configure observations rendered. An owner-scoped selection showed retained evidence and OES Scanner. Back returned through Auto Trader and Admin. | Check conflict and readback mismatch with controlled data. No production preference or participation write was made. |
| iPhone 13 Pro Max | Signed development app installed in place and launched. The process was observed after launch. | Confirm signed-in navigation, the two reference screens, Back and workspace retention, privacy, watch settings and account selection on this build. |
| Moto G Play | RAZER · [0.26.0-internal (26)](https://github.com/OtisExecutionSystems/ChaseINGreen/commit/5d9c871c252888e40292f754a2ae82c5c2344566) installed in place. Restored session, inspected Home, opened Admin and compact Users, reached a second batch of cards and refreshed. Self detail had no manual Gold choice and all four access controls were disabled. Cancel restored the filter and matching card positions. System Back dismissed details. Observation metrics refreshed. OES Scanner kept the selected direction after visiting Recent opportunities. | Test dedicated role fixtures, allowed saves, denied requests, larger text, populated scanner rankings, account switching and persistent workspace state. No production edits. |
| iPad and web | Apple shared source compiled for iOS. | No physical iPad or web qualification in this pass. |

The inherited Apple version label is 1.1 (2612.21.7). Use the Git revision to identify this development candidate. No store distribution or backend deployment.

[Mac SwiftUI preview with synthetic accounts](unified-admin/mac-synthetic.png)

### RAZER evidence limits

- Moto G Play (2023), build 25 at 171061b3 exposed a manual Gold option and enabled self Secret access. Build 26 at 5d9c871c corrected both. The previous Aqua detail Back checks and personal-panel privacy checks were on build 25. Build 26 confirmed the initial and scrolled Home labels and the Users return paths.
- Build 26 passed full release lint with 21 warnings and two hints. The same 102 JVM tests passed under debug and release. These are separate from physical evidence.
- Keep Calendar, decision history, live intelligence, ML Lab, selected observations and episode reads open pending MACBOOK service evidence. No release, database or execution changes. Founder approval remains pending.
