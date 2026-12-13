INSERT INTO bank (code, name) VALUES
    ('NAP',     'NAP Bank'),
    ('COMMBAT', 'CommBat'),
    ('ANT',     'ANT Bank'),
    ('EASTPAC', 'Eastpac');

DELETE FROM bank WHERE code IN ('HARBOUR', 'LANEWAY');