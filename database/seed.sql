-- PulseVenue Seed Data (ISS-04 / Phase 2 #49)
-- Idempotent (ON CONFLICT DO NOTHING). IDs and starting values must stay in sync with the
-- in-memory defaults in backend PulseVenueService and the frontend demo constants.

-- opening_balance = balance at seed time (used by v_wallet_reconciliation).
-- w_organizer is the treasury: wallet top-ups are ledger transfers out of it, so money is never created.
INSERT INTO wallets (wallet_id, owner_name, role, balance, opening_balance, currency, updated_at) VALUES
('w_attendee_01', 'Alex Popescu (Attendee)',     'ATTENDEE',        180.00,    180.00, 'RON', 1762250000),
('w_attendee_02', 'Maria Ionescu (Attendee)',    'ATTENDEE',        250.00,    250.00, 'RON', 1762250000),
('w_attendee_03', 'Andrei Dumitru (Attendee)',   'ATTENDEE',        120.00,    120.00, 'RON', 1762250000),
('w_attendee_04', 'Elena Stan (Attendee)',       'ATTENDEE',        300.00,    300.00, 'RON', 1762250000),
('w_attendee_05', 'Mihai Georgescu (Attendee)',  'ATTENDEE',         95.00,     95.00, 'RON', 1762250000),
('w_bar_north',   'North Arena Bar POS',         'BARTENDER_POS',  5000.00,   5000.00, 'RON', 1762250000),
('w_bar_south',   'South Chill Bar POS',         'BARTENDER_POS',  3200.00,   3200.00, 'RON', 1762250000),
('w_bar_vip',     'VIP Lounge Bar POS',          'BARTENDER_POS',  7500.00,   7500.00, 'RON', 1762250000),
('w_organizer',   'PulseVenue Organizer Treasury','ORGANIZER',   1000000.00, 1000000.00, 'RON', 1762250000)
ON CONFLICT (wallet_id) DO NOTHING;

-- Resolution-10 H3 cells (base cell 21). The three new zones are siblings of the Main Stage cell.
-- status follows: NORMAL < 0.70 <= ELEVATED < bottleneck_threshold <= BOTTLENECK
INSERT INTO zones (zone_id, h3_index, name, zone_type, capacity, current_count, bottleneck_threshold, status, updated_at) VALUES
('Z_STAGE_MAIN', '8a2a1072b59ffff', 'Main Stage Arena', 'STAGE', 45000, 28500, 0.85, 'NORMAL',   1762250000), -- 63.3%
('Z_BAR_NORTH',  '8a2a1072b51ffff', 'North Main Bar',   'BAR',   15000, 11800, 0.85, 'ELEVATED', 1762250000), -- 78.7%
('Z_BAR_SOUTH',  '8a2a1072b12ffff', 'South Chill Bar',  'BAR',   18000,  4400, 0.85, 'NORMAL',   1762250000), -- 24.4%
('Z_BAR_VIP',    '8a2a1072b5a7fff', 'VIP Lounge Bar',   'BAR',    3000,  1500, 0.85, 'NORMAL',   1762250000), -- 50.0%
('Z_FOOD_COURT', '8a2a1072b5affff', 'Food Court',       'FOOD',  10000,  3500, 0.85, 'NORMAL',   1762250000), -- 35.0%
('Z_GATE_MAIN',  '8a2a1072b5b7fff', 'Main Entrance Gate','GATE', 12000,  2600, 0.85, 'NORMAL',   1762250000)  -- 21.7%
ON CONFLICT (zone_id) DO NOTHING;
