# PulseVenue — UI Design Specification

**Role:** Frontend Developer & UI/UX Designer  
**Related Issues:** ISS-07, ISS-16, ISS-26, ISS-47

## 1. Design System

PulseVenue uses a Festival Dark Theme designed for low-light
environments, changing festival lighting and reduced visual fatigue.

- Primary background: `#06171B`
- Panel background: `#0D2224`
- Elevated surface: `#142D31`
- Primary accent: `#FB9031`
- Primary text: `#F3F7FA`
- Secondary text: `#C6D8DB`
- Font family: Inter
- Minimum button height: 48px
- Visible keyboard focus indicators
- Existing PulseVenue arena-ring logo

The original design foundations are documented in
[ISS-07 Design Foundations](ISS-07_DESIGN_FOUNDATIONS.md).

## 2. Attendee Mobile Wallet

**Target viewport:** Mobile, below 480px.

Screen structure:

- Wallet selection
- Available balance
- Wallet top-up
- Signed payment QR
- QR expiration countdown and progress bar
- Automatic QR renewal
- Copy Token JSON
- Live flash discounts
- Recent settled transactions

Wallets, balances, transactions and active discounts are retrieved
from the backend and refreshed every five seconds.

Discount banners use a subtle border animation and respect the
user's `prefers-reduced-motion` setting.

## 3. Bartender Tablet POS

**Target viewport:** Tablet, 768–1024px.

Screen structure:

- Online/offline connection status
- Bar terminal selection
- Quick product selection and numeric keypad
- Camera QR scanner and manual token input
- Local cryptographic verification
- Pending offline transaction queue
- Batch synchronization and receipt history

The POS implementation is maintained separately under ISS-48.
The shared design system provides consistent colors, typography
and accessibility styles.

## 4. Organizer Dashboard

**Target viewport:** Desktop, with responsive tablet and mobile layouts.

Screen structure:

- Live attendee, bottleneck and discount KPIs
- 8,000 / 80,000-agent simulation controls
- Surge zone selection
- Simulation report
- H3 zone occupancy cards
- Semantic status indicators
- Manual telemetry controls
- Active flash discounts
- Recent ledger transactions

Zone names, H3 indices, capacities and occupancy values are loaded
directly from the backend, eliminating hardcoded zone names.

The occupancy grid uses three columns on desktop, two on tablet
and one on mobile.

## 5. WCAG 2.2 Accessibility Audit

| Element | Foreground | Background | Contrast |
|---|---|---|---:|
| Primary text | #F3F7FA | #0D2224 | 15.33:1 |
| Secondary text | #C6D8DB | #142D31 | 9.83:1 |
| Primary button | #101820 | #FB9031 | 7.78:1 |
| NORMAL badge | #BBF7D0 | #153D2C | 9.98:1 |
| ELEVATED badge | #FDE68A | #423819 | 9.31:1 |
| BOTTLENECK badge | #FECACA | #452329 | 9.52:1 |
| OFFLINE badge | #DBEAFE | #20354D | 10.26:1 |

All evaluated text color pairs exceed the WCAG AA minimum
contrast ratio of 4.5:1 for normal text.

The updated standalone BOTTLENECK and OFFLINE colors achieve
5.24:1 and 5.70:1 respectively against the elevated surface.

Additional accessibility measures:

- Minimum 48px button and form-control height
- Icons and text labels instead of color-only status indicators
- Visible keyboard focus
- Accessible form labels
- Responsive layouts
- Reduced-motion support
- Accessible status and error messages

These checks concern the implemented design rules and evaluated
color combinations, not a complete WCAG conformance certification.

## 6. API Integration

The shared `pulseVenueClient.js` centralizes requests to:

- GET `/api/v1/state`
- POST `/api/v1/qr/generate`
- POST `/api/v1/wallets/topup`
- POST `/api/v1/telemetry/simulate-tick`
- POST `/api/v1/simulator/run-wave`

## 7. Local Functional Verification

- Wallet selection and balance retrieval verified.
- Wallet top-up and transaction history verified.
- QR generation and countdown verified.
- Live H3 zone hydration verified.
- 80,000-agent simulation verified.
- One local simulation completed in 1,703 ms.
- The simulation detected one bottleneck, generated one active
  discount and synchronized 50 sample transactions.

The measured simulation latency is specific to the local test run.