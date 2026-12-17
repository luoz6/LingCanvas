#requires -Version 7.2
# Optional fixture for the local Compose database. Use -Clear to remove only these votes.
param([switch] $Clear)
$ErrorActionPreference = 'Stop'

# A narrow negative ID range keeps test votes separate from real (positive) account IDs.
$counts = @{
    starlight = 827; audio = 315; bouquet = 556; boat = 287; fox = 743; kyoto = 612
    amber = 142; pigment = 421; poppies = 95; facets = 173; tabby = 468; time = 219
    neon = 659; grove = 72; tide = 339; bird = 126; sneaker = 391; ridge = 280
    city = 251; sparks = 382; fern = 63; refuge = 488; river = 182; highland = 330
    aurora = 914; acorn = 205; curve = 137; liquid = 563; instant = 109; shore = 358
    elephant = 193; portal = 279; sage = 48; canyon = 267; skyline = 344; lion = 514
    folds = 32; lens = 149; velvet = 203; westminster = 236; forage = 157; spectrum = 81
    latte = 324; midnight = 805; studio = 57; scraps = 24; mirror = 428; avenue = 166
}
$values = ($counts.GetEnumerator() | ForEach-Object { "('$($_.Key)', $($_.Value))" }) -join ",`n"
$insert = if (!$Clear) {
    @'
INSERT INTO reference_like (reference_id, user_id)
WITH RECURSIVE votes(n) AS (
    SELECT 1 UNION ALL SELECT n+1 FROM votes WHERE n < 999
)
SELECT reference_id, -2600000-n FROM gallery_fixture JOIN votes ON n <= total;
'@
}

$sql = @"
CREATE TEMPORARY TABLE gallery_fixture (
    reference_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    total INT UNIQUE NOT NULL CHECK(total BETWEEN 1 AND 999)
);
INSERT INTO gallery_fixture VALUES $values;
START TRANSACTION;
DELETE l FROM reference_like l JOIN gallery_fixture f USING (reference_id)
WHERE l.user_id BETWEEN -2600999 AND -2600001;
$insert
COMMIT;
SELECT COUNT(DISTINCT reference_id) AS images, COUNT(*) AS test_votes
FROM reference_like WHERE user_id BETWEEN -2600999 AND -2600001;
"@
$sql | docker exec -i lingcanvas-ai-v0-mysql-1 sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot ai_creation_db'
if ($LASTEXITCODE) { throw 'Local gallery fixture update failed.' }
