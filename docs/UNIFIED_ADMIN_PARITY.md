# Unified Admin • P0 review

[GitHub coordination and device evidence](https://github.com/OtisExecutionSystems/ChaseINGreen/issues/4) · Founder approval pending

This is the shared Admin matrix for MACBOOK and RAZER. Update this file when either implementation changes. Preserve the two private iOS references locally. Only synthetic records or fully concealed captures may appear in reports. Source review covers Apple 1a395e66 and Android 171061b3. A present control still needs a device test.

| Workflow | iPhone, iPad and macOS | Android | Gate |
|---|---|---|---|
| Admin | Gold Pending Actions entry, Overview, Brokers, Trading Operations, Learning and System | Same groups and enrollment review | Verify queue count, unavailable state and refresh without approving requests |
| Users | Nine tiles, Activity & sources, compact cards, 30 at a time. Mac also offers Table view | Nine tiles, sources, compact cards, 30 at a time | Compare against private references at default and larger text sizes |
| Directory | Search includes tester group. Filter, sort by name, newest, last activity or membership | Same four sorts and group search | Check empty state, loading more, row selection and Back with search and scroll retained |
| Customer detail | Alias, tester group, version, notes, access history, review, changed fields only and explicit clears | Editor, history and review inside customer details | Cancel with zero writes. Verify authorized save and reload using a dedicated test identity only |
| Access | Existing overrides preserved. Automatic and Admin are selectable. Self and unknown identity cannot edit access | Gold also selectable. Self restriction differs for secret access | Resolve entitlement and self-edit differences before qualification. Keep billing separate |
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
| Moto G Play | Android source reviewed through 171061b3. | RAZER to record physical run, build SHA, functional results and concealed screenshots in issue #4. |
| iPad and web | Apple shared source compiled for iOS. | No physical iPad or web qualification in this pass. |

The inherited Apple version label is 1.1 (2612.21.7). Use the Git revision to identify this development candidate. No store distribution or backend deployment.

[Mac SwiftUI preview with synthetic accounts](unified-admin/mac-synthetic.png)
