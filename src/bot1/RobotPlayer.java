package bot1;

// package yourpackage;

import battlecode.common.*;

/**
 * Battlecode 2026: Uneasy Alliances
 * Strategy baseline:
 * - Rat King: spawn economy early, place cat traps around base, maintain shared-array "task board"
 * - Baby Rats: roles (miner/scout/defender), mine cheese -> return -> transfer to rat king
 * - Navigation: lightweight greedy + obstacle fallback (Bug-ish)
 * - Cat avoidance: flee when cats are close
 * - Communication: squeak coarse cheese locations; rat king writes them into a shared ring buffer
 *
 * Notes:
 * - This bot is intentionally conservative about backstabbing (late/only if clearly favorable).
 * - Attack logic uses canAttack/attack(loc, cheeseSpend) via Micro.tryBite().
 */
public class RobotPlayer {

    // ===== Shared Array Protocol (64 ints, each 0..1023) =====
    // Store base center coordinates with +1 sentinel so 0 means "unset".
    private static final int SA_BASE_X = 0; // store (x + 1)
    private static final int SA_BASE_Y = 1; // store (y + 1)

    // Cheese ring buffer (coarse positions encoded into 10 bits)
    private static final int SA_CHEESE_PTR = 2; // 0..7
    private static final int SA_CHEESE_START = 8; // 8..15 (8 slots)

    // Backstab intent (0 = cooperate, 1 = prepare, 2 = commit)
    private static final int SA_BACKSTAB_INTENT = 16;

    // ===== Role assignment =====
    private static final int ROLE_SCOUT = 0;
    private static final int ROLE_MINER = 1;
    private static final int ROLE_DEFENDER = 2;
    private static final int ROLE_RAIDER = 3;

    private static RobotController rc;
    private static Team myTeam;
    private static Team enemyTeam;
    private static int myId;

    // per-robot persistent state
    private static int role = -1;
    private static MapLocation base;         // cached base center
    private static MapLocation target;       // current movement goal
    private static int lastTargetRound = -999999;

    // lightweight PRNG (deterministic)
    private static int rng;

    private static final Direction[] DIRS = {
            Direction.NORTH, Direction.NORTHEAST, Direction.EAST, Direction.SOUTHEAST,
            Direction.SOUTH, Direction.SOUTHWEST, Direction.WEST, Direction.NORTHWEST
    };

    public static void run(RobotController controller) {
        rc = controller;
        myTeam = rc.getTeam();
        enemyTeam = myTeam.opponent();
        myId = rc.getID();
        rng = mix(myId * 1103515245 + 12345);

        // deterministic role split
        if (rc.getType() == UnitType.BABY_RAT) {
            int m = Math.floorMod(myId, 10);
            if (m <= 1) role = ROLE_SCOUT;         // 20%
            else if (m <= 6) role = ROLE_MINER;    // 50%
            else role = ROLE_DEFENDER;             // 30%
        }

        while (true) {
            try {
                perTurnCacheBase();

                if (rc.getType() == UnitType.RAT_KING) {
                    runRatKing();
                } else if (rc.getType() == UnitType.BABY_RAT) {
                    runBabyRat();
                } else {
                    // Cats are NPCs; ignore.
                }
            } catch (GameActionException e) {
                // Avoid crashing the robot; most actions are guarded by can* checks.
            } catch (Throwable t) {
                // Defensive: prevent unexpected runtime errors from killing the bot.
            } finally {
                Clock.yield();
            }
        }
    }

    // ====== RAT KING LOGIC ======

    private static void runRatKing() throws GameActionException {
        final int round = rc.getRoundNum();

        // On first few rounds, publish base location.
        publishBaseIfNeeded();

        // Read squeaks (last 5 rounds when roundNum = -1) and publish cheese coords to shared ring.
        // (Squeaks include a single int messageContent; we use it as encoded half-tile cheese location.)
        absorbSqueaksIntoCheeseRing();

        // Place a few cat traps around base early (cooperation only).
        if (rc.isCooperation()) {
            tryPlaceCatTrapsNearSelf();
        }

        // Spawn baby rats early / when affordable.
        trySpawnBabyRatEconomy();

        // If we can become a rat king (upgrade) is irrelevant here (we already are one).
        // Rat kings should mostly sit + act as hub; optional: turn slowly to scan.
        maybeScanTurn();

        // If threatened closely by cat/enemy, bite if possible (see Micro.tryBite()).
        Micro.tryBiteBestAdjacentTarget();
    }

    private static void publishBaseIfNeeded() throws GameActionException {
        int bx = rc.readSharedArray(SA_BASE_X);
        int by = rc.readSharedArray(SA_BASE_Y);
        if (bx == 0 || by == 0) {
            MapLocation me = rc.getLocation();
            // store x+1, y+1 (0 means unset)
            rc.writeSharedArray(SA_BASE_X, clampTo1023(me.x + 1));
            rc.writeSharedArray(SA_BASE_Y, clampTo1023(me.y + 1));
            base = me;
        }
    }

    private static void absorbSqueaksIntoCheeseRing() throws GameActionException {
        // last 5 rounds of squeaks (roundNum = -1)
        Message[] msgs = rc.readSqueaks(-1);
        if (msgs == null || msgs.length == 0) return;

        int ptr = rc.readSharedArray(SA_CHEESE_PTR);
        if (ptr < 0 || ptr > 7) ptr = 0;

        for (int i = 0; i < msgs.length; i++) {
            int enc = msgs[i].getBytes(); // messageContent
            // We only accept valid encoded half-locations (0 means "unused")
            if (enc >= 1 && enc <= 1023) {
                rc.writeSharedArray(SA_CHEESE_START + ptr, enc);
                ptr = (ptr + 1) & 7;
            }
        }
        rc.writeSharedArray(SA_CHEESE_PTR, ptr);
    }

    private static void trySpawnBabyRatEconomy() throws GameActionException {
        if (!rc.isActionReady()) return;

        // Avoid spawning if cheese is low (rat kings consume cheese each round).
        int globalCheese = rc.getGlobalCheese();
        if (globalCheese < 250) return;

        // Spawn cost scales; cap aggressive spawning when it becomes expensive.
        int cost = rc.getCurrentRatCost();
        if (cost > 90) return;

        // Find a legal adjacent spawn location around any part of the 3x3 rat king.
        MapLocation[] parts = rc.getAllPartLocations();
        for (int p = 0; p < parts.length; p++) {
            MapLocation part = parts[p];
            for (int d = 0; d < 8; d++) {
                MapLocation spawn = part.add(DIRS[d]);
                if (rc.canBuildRat(spawn)) {
                    rc.buildRat(spawn);
                    return;
                }
            }
        }
    }

    private static void tryPlaceCatTrapsNearSelf() throws GameActionException {
        if (!rc.isActionReady()) return;

        // Budget: don't spam when cheese is low.
        if (rc.getGlobalCheese() < 400) return;

        // Place up to a couple traps on the perimeter around our 3x3.
        MapLocation[] parts = rc.getAllPartLocations();
        int placed = 0;

        for (int p = 0; p < parts.length && placed < 2; p++) {
            MapLocation part = parts[p];
            for (int d = 0; d < 8 && placed < 2; d++) {
                MapLocation loc = part.add(DIRS[d]);
                if (!rc.onTheMap(loc)) continue;

                // Don't place on occupied or illegal tiles; canPlaceCatTrap enforces rules.
                if (rc.canPlaceCatTrap(loc)) {
                    rc.placeCatTrap(loc);
                    placed++;
                }
            }
        }
    }

    private static void maybeScanTurn() throws GameActionException {
        if (!rc.isTurningReady()) return;

        // Slow scan: occasionally rotate to widen sense coverage (baby rats have cones; kings are 360,
        // but turning can still matter for some operations/consistency).
        if ((rc.getRoundNum() + myId) % 13 == 0) {
            Direction cur = rc.getDirection();
            Direction nxt = cur.rotateRight();
            if (rc.canTurn(nxt)) rc.turn(nxt);
        }
    }

    // ====== BABY RAT LOGIC ======

    private static void runBabyRat() throws GameActionException {
        // If carried/thrown, we can’t act/move meaningfully; avoid wasting bytecode.
        if (rc.isBeingCarried() || rc.isBeingThrown()) {
            // Optionally squeak distress; usually bad (cats hear squeaks), so we stay quiet.
            return;
        }

        // Opportunistic: pick up cheese on/adjacent.
        tryPickUpNearbyCheese();

        // If carrying a rat, decide drop/throw (simple policy).
        handleCarryIfAny();

        // If we have raw cheese, prioritize depositing when near rat king.
        if (rc.getRawCheese() > 0) {
            if (tryTransferToNearbyRatKing()) return;
        }

        // Role switching in backstab: more defense/raiding.
        if (!rc.isCooperation() && role == ROLE_MINER && (myId & 1) == 0) {
            role = ROLE_DEFENDER;
        }

        // Emergency cat avoidance overrides everything.
        RobotInfo nearestCat = senseNearestCat();
        if (nearestCat != null) {
            int d2 = rc.getLocation().distanceSquaredTo(nearestCat.getLocation());
            if (d2 <= 25) {
                fleeFrom(nearestCat.getLocation());
                return;
            }
        }

        // Combat if in backstabbing and enemy adjacent.
        if (!rc.isCooperation()) {
            if (Micro.tryBiteBestAdjacentTarget()) return;
            // Try to kidnap weak enemy baby rats (can trigger backstab, but we're already there).
            tryKidnapEnemyIfGood();
        }

        // Role behaviors.
        switch (role) {
            case ROLE_SCOUT:
                doScout();
                break;
            case ROLE_MINER:
                doMiner();
                break;
            case ROLE_DEFENDER:
                doDefender();
                break;
            default:
                doMiner();
        }
    }

    private static void doScout() throws GameActionException {
        // Scouts: explore; when see cheese, squeak encoded location (only if cat not nearby).
        MapLocation cheeseLoc = findBestVisibleCheese(/*preferAmount=*/true);
        if (cheeseLoc != null) {
            if (senseNearestCat() == null && rc.isActionReady()) {
                int enc = encodeHalf(cheeseLoc);
                if (enc >= 1 && enc <= 1023) rc.squeak(enc);
            }
            // Optionally lead miners by moving toward cheese.
            moveToward(cheeseLoc);
            return;
        }

        // No cheese: wander toward map center with randomness.
        MapLocation center = new MapLocation(rc.getMapWidth() / 2, rc.getMapHeight() / 2);
        if (rand01() < 0.15 && base != null) {
            // occasionally return near base to escort
            moveToward(base);
        } else {
            moveToward(jitter(center, 6));
        }
    }

    private static void doMiner() throws GameActionException {
        // If loaded, return to base.
        int raw = rc.getRawCheese();
        if (raw >= 35) {
            if (base != null) moveToward(base);
            else moveToward(new MapLocation(rc.getMapWidth() / 2, rc.getMapHeight() / 2));
            return;
        }

        // Prefer locally visible cheese.
        MapLocation cheeseLoc = findBestVisibleCheese(/*preferAmount=*/true);
        if (cheeseLoc != null) {
            moveToward(cheeseLoc);
            return;
        }

        // Otherwise, pull from shared "cheese ring" occasionally.
        if (target == null || rc.getRoundNum() - lastTargetRound > 25) {
            MapLocation fromBoard = pickCheeseFromSharedRing();
            if (fromBoard != null) {
                target = fromBoard;
                lastTargetRound = rc.getRoundNum();
            }
        }

        if (target != null) {
            // Close-range re-scan to snap onto actual cheese pile
            if (rc.getLocation().distanceSquaredTo(target) <= 16) {
                MapLocation snap = findBestVisibleCheese(true);
                if (snap != null) target = snap;
            }
            moveToward(target);
            // If we arrived-ish and still no cheese, clear target.
            if (rc.getLocation().distanceSquaredTo(target) <= 2 && !isCheeseAtOrAdjacent(target)) {
                target = null;
            }
        } else {
            // explore around base or toward center
            if (base != null) moveToward(jitter(base, 10));
            else moveToward(new MapLocation(rc.getMapWidth() / 2, rc.getMapHeight() / 2));
        }
    }

    private static void doDefender() throws GameActionException {
        // Defenders: stay near base, intercept threats.
        if (base != null) {
            int d2 = rc.getLocation().distanceSquaredTo(base);
            if (d2 > 160) {
                moveToward(base);
                return;
            }
        }

        // In cooperation: focus cats; in backstab: also focus enemy.
        Micro.tryBiteBestAdjacentTarget();

        // Hover in a small ring around base.
        if (base != null && rand01() < 0.35) {
            moveToward(jitter(base, 5));
        } else {
            // small random step to avoid clumping
            tryRandomStep();
        }
    }

    // ====== SENSING / RESOURCE ======

    private static void tryPickUpNearbyCheese() throws GameActionException {
        if (!rc.isActionReady()) return;

        MapLocation me = rc.getLocation();
        // Check current + 8 neighbors; canPickUpCheese enforces legal pickup.
        for (int i = 0; i < 8; i++) {
            MapLocation loc = me.add(DIRS[i]);
            if (rc.canPickUpCheese(loc)) {
                rc.pickUpCheese(loc);
                return;
            }
        }
        if (rc.canPickUpCheese(me)) rc.pickUpCheese(me);
    }

    private static boolean tryTransferToNearbyRatKing() throws GameActionException {
        if (!rc.isActionReady()) return false;
        int raw = rc.getRawCheese();
        if (raw <= 0) return false;

        RobotInfo[] allies = rc.senseNearbyRobots(-1, myTeam);
        RobotInfo bestKing = null;
        int bestD2 = 1_000_000;

        for (int i = 0; i < allies.length; i++) {
            RobotInfo ri = allies[i];
            if (ri.getType() == UnitType.RAT_KING) {
                int d2 = rc.getLocation().distanceSquaredTo(ri.getLocation());
                if (d2 < bestD2) {
                    bestD2 = d2;
                    bestKing = ri;
                }
            }
        }

        if (bestKing != null) {
            MapLocation k = bestKing.getLocation();
            int amt = raw; // dump all
            if (rc.canTransferCheese(k, amt)) {
                rc.transferCheese(k, amt);
                target = null;
                return true;
            }
        }
        return false;
    }

    private static RobotInfo senseNearestCat() throws GameActionException {
        RobotInfo[] robots = rc.senseNearbyRobots();
        RobotInfo best = null;
        int bestD2 = 1_000_000;

        for (int i = 0; i < robots.length; i++) {
            RobotInfo ri = robots[i];
            if (ri.getType() == UnitType.CAT) {
                int d2 = rc.getLocation().distanceSquaredTo(ri.getLocation());
                if (d2 < bestD2) {
                    bestD2 = d2;
                    best = ri;
                }
            }
        }
        return best;
    }

    private static MapLocation findBestVisibleCheese(boolean preferAmount) throws GameActionException {
        // senseNearbyMapInfos() returns all senseable locations (within vision cone). :contentReference[oaicite:1]{index=1}
        MapInfo[] infos = rc.senseNearbyMapInfos();
        MapLocation me = rc.getLocation();

        MapLocation best = null;
        int bestScore = -1;

        for (int i = 0; i < infos.length; i++) {
            MapInfo mi = infos[i];
            int c = mi.getCheeseAmount(); // cheese on this tile
            if (c <= 0) continue;

            MapLocation loc = mi.getMapLocation();
            int d2 = me.distanceSquaredTo(loc);

            // Score: cheese weighted / distance.
            int score;
            if (preferAmount) score = (c * 50) - d2;
            else score = 1000 - d2;

            if (score > bestScore) {
                bestScore = score;
                best = loc;
            }
        }
        return best;
    }

    private static boolean isCheeseAtOrAdjacent(MapLocation loc) throws GameActionException {
        // Quick local probe using senseMapInfo if possible.
        if (loc == null) return false;
        MapLocation me = rc.getLocation();
        if (me.distanceSquaredTo(loc) <= 2 && rc.canSenseLocation(loc)) {
            return rc.senseMapInfo(loc).getCheeseAmount() > 0;
        }
        // otherwise check immediate neighbors around us
        if (!rc.canSenseLocation(me)) return false;
        MapInfo[] infos = rc.senseNearbyMapInfos(8);
        for (int i = 0; i < infos.length; i++) {
            if (infos[i].getCheeseAmount() > 0) return true;
        }
        return false;
    }

    private static MapLocation pickCheeseFromSharedRing() throws GameActionException {
        // Read a few entries; pick nearest.
        MapLocation me = rc.getLocation();
        MapLocation best = null;
        int bestD2 = 1_000_000;

        // Try 4 random-ish slots to reduce contention.
        for (int k = 0; k < 4; k++) {
            int idx = (randInt() & 7);
            int enc = rc.readSharedArray(SA_CHEESE_START + idx);
            if (enc <= 0) continue;
            MapLocation coarse = decodeHalf(enc);
            int d2 = me.distanceSquaredTo(coarse);
            if (d2 < bestD2) {
                bestD2 = d2;
                best = coarse;
            }
        }
        return best;
    }

    // ====== MOVEMENT / NAV ======

    private static void fleeFrom(MapLocation threat) throws GameActionException {
        if (!rc.isMovementReady()) return;

        MapLocation me = rc.getLocation();
        Direction away = threat.directionTo(me);
        Direction bestDir = null;
        int bestD2 = me.distanceSquaredTo(threat);

        // Evaluate all 8 steps; choose move that increases distance most.
        for (int i = 0; i < 8; i++) {
            Direction d = rotate(away, i);
            if (!rc.canMove(d)) continue;
            MapLocation nxt = me.add(d);
            int d2 = nxt.distanceSquaredTo(threat);
            if (d2 > bestD2) {
                bestD2 = d2;
                bestDir = d;
            }
        }

        if (bestDir != null) {
            moveWithFacingPreference(bestDir);
        } else {
            // If boxed in, attempt any legal move.
            tryRandomStep();
        }
    }

    private static void moveToward(MapLocation goal) throws GameActionException {
        if (goal == null || !rc.isMovementReady()) return;

        MapLocation me = rc.getLocation();
        if (me.equals(goal)) return;

        Direction desired = me.directionTo(goal);
        if (desired == Direction.CENTER) return;

        // Greedy with obstacle fallback
        if (rc.canMove(desired)) {
            moveWithFacingPreference(desired);
            return;
        }

        // Try slight deviations
        Direction left = desired.rotateLeft();
        Direction right = desired.rotateRight();
        if (rc.canMove(left)) {
            moveWithFacingPreference(left);
            return;
        }
        if (rc.canMove(right)) {
            moveWithFacingPreference(right);
            return;
        }

        // Wider sweep
        for (int k = 2; k <= 4; k++) {
            Direction dl = rotateLeft(desired, k);
            Direction dr = rotateRight(desired, k);
            if (rc.canMove(dl)) { moveWithFacingPreference(dl); return; }
            if (rc.canMove(dr)) { moveWithFacingPreference(dr); return; }
        }
    }

    private static void moveWithFacingPreference(Direction step) throws GameActionException {
        // Prefer to face the direction before moving so moveForward() can be used.
        // (Forward/strafe costs differ in spec; this reduces strafe usage.) :contentReference[oaicite:2]{index=2}
        if (rc.isTurningReady() && rc.canTurn(step) && rc.getDirection() != step) {
            rc.turn(step);
        }
        if (!rc.isMovementReady()) return;

        if (rc.getDirection() == step && rc.canMoveForward()) {
            rc.moveForward();
        } else if (rc.canMove(step)) {
            rc.move(step);
        }
    }

    private static void tryRandomStep() throws GameActionException {
        if (!rc.isMovementReady()) return;
        for (int i = 0; i < 8; i++) {
            Direction d = DIRS[(randInt() >>> 1) & 7];
            if (rc.canMove(d)) {
                moveWithFacingPreference(d);
                return;
            }
        }
    }

    // ====== KIDNAPPING / THROWING ======

    private static void handleCarryIfAny() throws GameActionException {
        RobotInfo carried = rc.getCarrying();
        if (carried == null) return;

        // In backstab: if carrying enemy, we can throw toward cats/enemies; else drop safely.
        if (!rc.isCooperation() && rc.canThrowRat()) {
            // If a cat is roughly in front within short distance, throwing can "feed" the cat.
            RobotInfo cat = senseNearestCat();
            if (cat != null) {
                Direction face = rc.getDirection();
                MapLocation me = rc.getLocation();
                MapLocation catLoc = cat.getLocation();
                Direction toCat = me.directionTo(catLoc);
                int d2 = me.distanceSquaredTo(catLoc);
                if (toCat == face && d2 <= 64) { // within ~8 tiles path max
                    rc.throwRat();
                    return;
                }
            }
        }

        // Otherwise drop to a safe adjacent tile.
        for (int i = 0; i < 8; i++) {
            Direction d = DIRS[i];
            if (rc.canDropRat(d)) {
                rc.dropRat(d);
                return;
            }
        }
    }

    private static void tryKidnapEnemyIfGood() throws GameActionException {
        if (!rc.isActionReady()) return;
        if (rc.getCarrying() != null) return;

        // Look for adjacent enemy baby rats that are weak or facing away.
        RobotInfo[] near = rc.senseNearbyRobots(2);
        MapLocation me = rc.getLocation();
        int myHP = rc.getHealth();

        for (int i = 0; i < near.length; i++) {
            RobotInfo ri = near[i];
            if (ri.getTeam() != enemyTeam) continue;
            if (ri.getType() != UnitType.BABY_RAT) continue;

            MapLocation eloc = ri.getLocation();
            if (me.distanceSquaredTo(eloc) > 2) continue;

            boolean weaker = ri.getHealth() < myHP;
            boolean facingAway = !canBabySeeDirection(ri.getDirection(), eloc.directionTo(me));

            if ((weaker || facingAway) && rc.canCarryRat(eloc)) {
                rc.carryRat(eloc);
                return;
            }
        }
    }

    // ====== MICRO / COMBAT ======

    private static class Micro {

        /**
         * Attempt to bite the best adjacent target:
         * - In cooperation: prioritize cats
         * - In backstab: prioritize enemy rat kings > enemy baby rats > cats
         *
         * Returns true if a bite was executed.
         */
        static boolean tryBiteBestAdjacentTarget() throws GameActionException {
            if (!rc.isActionReady()) return false;

            RobotInfo[] near = rc.senseNearbyRobots(2);
            if (near == null || near.length == 0) return false;

            RobotInfo best = null;
            int bestPrio = -1;

            for (int i = 0; i < near.length; i++) {
                RobotInfo ri = near[i];
                MapLocation loc = ri.getLocation();
                if (rc.getLocation().distanceSquaredTo(loc) > 2) continue;

                int prio = priority(ri);
                if (prio > bestPrio) {
                    bestPrio = prio;
                    best = ri;
                }
            }

            if (best == null) return false;
            return tryBite(best.getLocation(), /*cheeseSpend=*/0);
        }

        private static int priority(RobotInfo ri) {
            if (rc.isCooperation()) {
                return (ri.getType() == UnitType.CAT) ? 50 : -1;
            }
            // backstabbing
            if (ri.getTeam() == enemyTeam && ri.getType() == UnitType.RAT_KING) return 100;
            if (ri.getTeam() == enemyTeam && ri.getType() == UnitType.BABY_RAT) return 70;
            if (ri.getType() == UnitType.CAT) return 30;
            return -1;
        }

        /**
         * Attempt to attack a target at the given location.
         */
        private static boolean tryBite(MapLocation loc, int cheeseSpend) throws GameActionException {
            if (rc.canAttack(loc, cheeseSpend)) {
                rc.attack(loc, cheeseSpend);
                return true;
            }
            return false;
        }
    }

    // ====== BASE CACHING / ENCODING ======

    private static void perTurnCacheBase() throws GameActionException {
        // Refresh occasionally; base rarely changes.
        if (base != null && (rc.getRoundNum() - myId) % 31 != 0) return;

        int bx = rc.readSharedArray(SA_BASE_X);
        int by = rc.readSharedArray(SA_BASE_Y);
        if (bx > 0 && by > 0) {
            base = new MapLocation(bx - 1, by - 1);
        }
    }

    /**
     * Encode a MapLocation into 10 bits by halving coordinates (x>>1, y>>1) and adding +1 sentinel,
     * then packing 5 bits each:
     * enc = (xHalf+1) | ((yHalf+1) << 5), so enc is in [1..1023], and 0 can mean "empty".
     */
    private static int encodeHalf(MapLocation loc) {
        int xh = (loc.x >> 1) + 1;
        int yh = (loc.y >> 1) + 1;
        if (xh < 1) xh = 1;
        if (yh < 1) yh = 1;
        if (xh > 31) xh = 31;
        if (yh > 31) yh = 31;
        return (xh & 31) | ((yh & 31) << 5);
    }

    private static MapLocation decodeHalf(int enc) {
        int xh = (enc & 31) - 1;
        int yh = ((enc >>> 5) & 31) - 1;
        if (xh < 0) xh = 0;
        if (yh < 0) yh = 0;
        return new MapLocation(xh << 1, yh << 1);
    }

    // ====== VISION-CONE HELPERS ======
    // Baby rats have a 90-degree cone; approximate "can enemy see me" by checking if dirToMe is
    // facing / rotateLeft / rotateRight. (Discrete 8-dir cone.)
    private static boolean canBabySeeDirection(Direction facing, Direction dirToTarget) {
        if (dirToTarget == Direction.CENTER) return true;
        return dirToTarget == facing
                || dirToTarget == facing.rotateLeft()
                || dirToTarget == facing.rotateRight();
    }

    // ====== SMALL UTILS ======

    private static int clampTo1023(int v) {
        if (v < 0) return 0;
        if (v > 1023) return 1023;
        return v;
    }

    private static int mix(int x) {
        x ^= (x << 13);
        x ^= (x >>> 17);
        x ^= (x << 5);
        return x;
    }

    private static int randInt() {
        rng = mix(rng + 0x9E3779B9);
        return rng;
    }

    private static double rand01() {
        // deterministic pseudo-random in [0,1)
        int r = randInt();
        long u = (r & 0x7fffffffL);
        return (u / 2147483648.0);
    }

    private static MapLocation jitter(MapLocation center, int radius) {
        int dx = (randInt() % (2 * radius + 1)) - radius;
        int dy = (randInt() % (2 * radius + 1)) - radius;
        int x = clamp(center.x + dx, 0, rc.getMapWidth() - 1);
        int y = clamp(center.y + dy, 0, rc.getMapHeight() - 1);
        return new MapLocation(x, y);
    }

    private static int clamp(int v, int lo, int hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    private static Direction rotate(Direction d, int stepsRight) {
        Direction out = d;
        int k = stepsRight & 7;
        for (int i = 0; i < k; i++) out = out.rotateRight();
        return out;
    }

    private static Direction rotateLeft(Direction d, int steps) {
        Direction out = d;
        for (int i = 0; i < steps; i++) out = out.rotateLeft();
        return out;
    }

    private static Direction rotateRight(Direction d, int steps) {
        Direction out = d;
        for (int i = 0; i < steps; i++) out = out.rotateRight();
        return out;
    }
}
