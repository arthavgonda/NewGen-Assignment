-- Optional sample customers for a demo. Run after the application has created the tables once.
-- Ages below are as on 24-11-2026; change the business date if you want the boundary cases to line up.

INSERT INTO customer (name, date_of_birth, mobile, email, address, kyc_type, kyc_number, created_at) VALUES
('Aarav Sharma',  '1994-03-12', '9810012345', 'aarav.sharma@mail.com', 'B-14, Sector 50, Noida',     'PAN',      'ABKPS1234C',   NOW()),
('Diya Verma',    '2001-07-30', '9899023456', NULL,                    '22 Lajpat Nagar, New Delhi', 'AADHAAR',  '456712349876', NOW()),
('Kabir Mehta',   '1988-11-02', '9820034567', NULL,                    'Flat 7, Colaba, Mumbai',     'PAN',      'BKMPM4455Q',   NOW()),
-- 20 years old: fails the minimum age rule
('Ananya Rao',    '2006-01-15', '9845045678', NULL,                    'Indiranagar, Bengaluru',     'PASSPORT', 'N1234567',     NOW()),
-- exactly 21 on 24-11-2026
('Vikram Singh',  '2005-11-24', '9812098765', NULL,                    'Sector 15, Gurugram',        'PAN',      'EVSPS6655M',   NOW()),
-- 60 years old, still allowed
('Meera Iyer',    '1965-12-01', '9840078901', NULL,                    'Jayanagar, Bengaluru',       'AADHAAR',  '998877665544', NOW()),
-- 61 years old: fails the maximum age rule
('Suresh Pillai', '1965-11-24', '9847011223', NULL,                    'Kakkanad, Kochi',            'PAN',      'FSPPP3344N',   NOW());
