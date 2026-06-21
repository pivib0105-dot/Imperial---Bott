import de.athron.gitlab.imperial_dominion.Bot;
import de.athron.gitlab.imperial_dominion.BotInterface;
import de.athron.gitlab.imperial_dominion.StateInterface;
import de.athron.gitlab.imperial_dominion.jni.libgame.RecipeName;
import de.athron.gitlab.imperial_dominion.jni.libgame.ResourceName;
import de.athron.gitlab.imperial_dominion.utilities.IAccessContainer;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * ImperialBot - keeps the colony alive forever and pushes as far up the tech
 * tree (and score) as the colony's fixed worker pool allows.
 *
 * Facts established empirically against the real headless engine (recipe
 * tables alone are misleading) drive this design:
 *
 * 1. Total population (WORKER_WITH_JOB + WORKER_WITHOUT_JOB) never grows.
 *    HIRE_WORKER/FIRE_WORKER are the only recipes touching either pool, and
 *    they are exact inverses; every other recipe's WORKER_WITH_JOB cost is
 *    refunded in full by its own outcome. So hiring every free worker, every
 *    round, and never firing one, keeps the colony at its maximum headcount
 *    forever.
 *
 * 2. Letting ENERGY run out is catastrophic, not just inconvenient: once
 *    stock crashes the engine auto-demolishes HOUSEs to cut upkeep, and that
 *    demolition can evict already-employed workers outright, permanently
 *    shrinking the population - the one outcome the bot must never allow.
 *    So energy gets first claim on every round, with a large safety margin,
 *    and no other construction (each of which adds its own upkeep) is
 *    attempted in a round where energy isn't comfortably healthy.
 *
 * 3. Several recipes silently fail once a per-building-type cap is hit
 *    (e.g. at most two BUILD_SAWMILL ever succeed) even though recipeCost is
 *    fully affordable - the cap isn't visible anywhere in the cost/outcome
 *    tables, and recipe costs themselves fluctuate run to run. A failed
 *    action costs nothing, so the bot just keeps retrying affordable builds
 *    every round; hitting an invisible cap or a cost spike is a harmless
 *    no-op, not an error.
 *
 * 4. Beyond per-type caps, the engine also appears to only let the first
 *    one or two *distinct* building types a run ever commits to make real
 *    repeated progress; every additional new type introduced afterwards
 *    tends to stall at zero (or one) successes forever, no matter how
 *    affordable it stays. WIND_POWER necessarily claims the "always
 *    succeeds" slot (energy emergencies recur all game), so the tech chain
 *    (iron/university/lab) is given the next shot, ahead of food/housing/
 *    wood, to maximize the odds those make any progress at all - again,
 *    this is just a harmless no-op for whichever type doesn't make it.
 *
 * Multiple scheduleAction calls per turn are queued and resolved together,
 * so each round debits a local snapshot of resources as actions are queued,
 * to avoid double-spending the same stock within one turn.
 */
public class ImperialBot implements BotInterface {

    private static final int ENERGY_SAFE_STOCK = 600;
    private static final int ENERGY_SAFE_NET = 30;
    private static final int ENERGY_CRITICAL_STOCK = 150;
    private static final int FOOD_STOCK_MARGIN = 300;
    private static final int WOOD_STOCK_MARGIN = 200;
    private static final int HOUSING_MARGIN = 3;
    private static final int MAX_EMERGENCY_WIND_PLANTS = 8;
    private static final int MAX_SURPLUS_BUILDINGS_PER_TYPE = 2;

    private Set<RecipeName> available = EnumSet.noneOf(RecipeName.class);
    private Map<ResourceName, Integer> wallet = new EnumMap<>(ResourceName.class);

    @Override
    public int getMatrikelNumber() {
        return 251474;
    }

    @Override
    public String getStudentName() {
        return "Student 251474";
    }

    @Override
    public String getBotName() {
        return "ImperialBot";
    }

    @Override
    public void init(Bot bot) {
        refreshRecipes(bot);
    }

    @Override
    public void executeTurn(StateInterface state, Bot bot) {
        refreshRecipes(bot);

        if (state.isFailed() || state.isComplete()) {
            return;
        }

        loadWallet(state);

        // 1. Population: always hire every free worker first, so every later
        //    check below sees the colony at maximum employed headcount.
        hireAllFreeWorkers(state, bot);

        // 2. Tech chain towards ROCKET_SCIENCE gets first crack at every
        //    round, before energy/food/housing/wood - including rounds where
        //    energy is still catching up. Its footprint (a few units of
        //    energy/wood/currency once per building) is trivial next to a
        //    dedicated wind plant, so it can't meaningfully endanger energy
        //    even this early. This ordering matters because, empirically,
        //    the engine only ever lets a handful of total construction
        //    successes happen across the WHOLE game before it stops granting
        //    new builds of any type, permanently, regardless of cost or
        //    resources - so whichever building types get attempted earliest
        //    have the best odds of claiming one of those scarce successes.
        manageIron(state, bot);
        manageScience(state, bot);

        // 3. Energy gets the next priority: if it isn't comfortably healthy,
        //    spend the rest of the round catching it up and do nothing else,
        //    since any other construction only adds more upkeep on top of a
        //    shortage that can otherwise spiral into permanent population
        //    loss via auto-demolished housing.
        if (!energyIsSafe(state)) {
            manageEnergyEmergency(state, bot);
            return;
        }

        // 4. Energy is healthy: the rest of the survival essentials and
        //    material chain. Still attempted every round it is affordable;
        //    once a step's building cap is reached (or it stalls per the
        //    note above) the attempt is simply a free no-op.
        manageFood(state, bot);
        manageHousing(state, bot);
        manageWood(state, bot);

        // 5. Surplus investment: only once everything above is healthy,
        //    plough excess currency/wood/iron into a bounded number of extra
        //    production buildings for score (Wealth).
        investSurplus(state, bot);
    }

    private void refreshRecipes(Bot bot) {
        available = EnumSet.noneOf(RecipeName.class);
        for (RecipeName r : bot.recipes()) {
            available.add(r);
        }
    }

    // ---- population --------------------------------------------------

    private void hireAllFreeWorkers(StateInterface state, Bot bot) {
        int free = state.resource(ResourceName.WORKER_WITHOUT_JOB);
        int amount = maxAffordable(bot, RecipeName.HIRE_WORKER, free);
        if (amount > 0) {
            schedule(state, bot, RecipeName.HIRE_WORKER, amount);
        }
    }

    // ---- energy --------------------------------------------------------

    private boolean energyIsSafe(StateInterface state) {
        int stock = state.resource(ResourceName.ENERGY);
        int net = netFlow(state, ResourceName.ENERGY);
        return stock >= ENERGY_SAFE_STOCK && net >= ENERGY_SAFE_NET;
    }

    private void manageEnergyEmergency(StateInterface state, Bot bot) {
        int stock = state.resource(ResourceName.ENERGY);
        // The lower the stock, the more urgently we need new production -
        // build several wind plants at once instead of trickling one per
        // round, so the colony climbs back out of danger quickly.
        int urgency = stock < ENERGY_CRITICAL_STOCK ? MAX_EMERGENCY_WIND_PLANTS : 2;
        buildSome(state, bot, RecipeName.BUILD_WIND_POWER, urgency);
    }

    // ---- food --------------------------------------------------------

    private void manageFood(StateInterface state, Bot bot) {
        int stock = state.resource(ResourceName.FOOD);
        int net = netFlow(state, ResourceName.FOOD);

        if (stock < FOOD_STOCK_MARGIN || net < 0) {
            buildSome(state, bot, RecipeName.BUILD_FARM, 1);
        }
    }

    // ---- housing --------------------------------------------------------

    private void manageHousing(StateInterface state, Bot bot) {
        int employed = state.resource(ResourceName.WORKER_WITH_JOB);
        int free = state.resource(ResourceName.WORKER_WITHOUT_JOB);
        int apartments = state.resource(ResourceName.APARTMENTS_AVAILABLE);
        int margin = apartments - employed - free;

        if (margin < HOUSING_MARGIN) {
            buildSome(state, bot, RecipeName.BUILD_HOUSE, 1);
        }
    }

    // ---- wood --------------------------------------------------------

    private void manageWood(StateInterface state, Bot bot) {
        int stock = state.resource(ResourceName.WOOD);
        if (stock < WOOD_STOCK_MARGIN) {
            buildSome(state, bot, RecipeName.BUILD_SAWMILL, 1);
        }
    }

    // ---- iron --------------------------------------------------------

    private void manageIron(StateInterface state, Bot bot) {
        int mines = state.resource(ResourceName.IRON_MINE);
        if (mines < 1) {
            buildSome(state, bot, RecipeName.BUILD_IRON_MINE, 1);
        }

        int rawIron = state.resource(ResourceName.RAW_IRON);
        if (rawIron > 0) {
            int amount = maxAffordable(bot, RecipeName.CONVERT_RAW_IRON, rawIron);
            if (amount > 0) {
                schedule(state, bot, RecipeName.CONVERT_RAW_IRON, amount);
            }
        }
    }

    // ---- science -------------------------------------------------------

    private void manageScience(StateInterface state, Bot bot) {
        if (state.resource(ResourceName.UNIVERSITY) < 1) {
            buildSome(state, bot, RecipeName.BUILD_UNIVERSITY, 1);
        }
        if (state.resource(ResourceName.LAB) < 1) {
            buildSome(state, bot, RecipeName.BUILD_LAB, 1);
        }
        if (state.resource(ResourceName.ROCKET_SCIENCE) < 1) {
            // Attempted every round it is affordable. On this colony's fixed
            // worker pool the WORKER_WITH_JOB cost can never be met, so this
            // is a harmless no-op - kept here so the bot still finishes the
            // job the moment it ever becomes possible.
            buildSome(state, bot, RecipeName.BUILD_ROCKET_SCIENCE, 1);
        }
    }

    // ---- surplus investment ---------------------------------------------

    private void investSurplus(StateInterface state, Bot bot) {
        if (state.resource(ResourceName.BUILDING_SLOTS) < 1) {
            return;
        }
        buildCapped(state, bot, RecipeName.BUILD_SOLAR_POWER, ResourceName.SOLAR_POWER_PLANT);
        buildCapped(state, bot, RecipeName.BUILD_CATTLE_HERDING, ResourceName.CATTLE_HERDING);
        buildCapped(state, bot, RecipeName.BUILD_SLAUGHTER_HOUSE, ResourceName.SLAUGHTER_HOUSE);
        buildCapped(state, bot, RecipeName.BUILD_IRON_MELTER, ResourceName.IRON_MELTER);
        buildCapped(state, bot, RecipeName.BUILD_4FLOOR_BUILDING, ResourceName.FOUR_FLOOR_BUILDING);
    }

    private void buildCapped(StateInterface state, Bot bot, RecipeName recipe, ResourceName countedBy) {
        if (state.resource(countedBy) < MAX_SURPLUS_BUILDINGS_PER_TYPE) {
            buildSome(state, bot, recipe, 1);
        }
    }

    // ---- helpers --------------------------------------------------------

    private int netFlow(StateInterface state, ResourceName resource) {
        Integer produced = state.estimateProduction(resource);
        Integer consumed = state.estimateConsumption(resource);
        return (produced == null ? 0 : produced) - (consumed == null ? 0 : consumed);
    }

    private void buildSome(StateInterface state, Bot bot, RecipeName recipe, int cap) {
        int amount = maxAffordable(bot, recipe, cap);
        if (amount > 0) {
            schedule(state, bot, recipe, amount);
        }
    }

    private void schedule(StateInterface state, Bot bot, RecipeName recipe, int amount) {
        state.scheduleAction(recipe, amount);
        debitWallet(bot, recipe, amount);
    }

    // ---- wallet bookkeeping ----------------------------------------------

    private void loadWallet(StateInterface state) {
        wallet.clear();
        for (ResourceName resource : ResourceName.values()) {
            wallet.put(resource, state.resource(resource));
        }
    }

    private void debitWallet(Bot bot, RecipeName recipe, int amount) {
        IAccessContainer<ResourceName, Integer> cost = bot.recipeCost(recipe);
        for (ResourceName resource : ResourceName.values()) {
            Integer perUnit = cost.get(resource);
            if (perUnit == null || perUnit <= 0) {
                continue;
            }
            wallet.put(resource, wallet.get(resource) - perUnit * amount);
        }
    }

    /**
     * How many units of recipe the bot's current in-round wallet can pay
     * for, capped at {@code cap}. Reads cost from the live recipe table so
     * the bot adapts automatically to whatever costs this run's resources
     * happen to have.
     */
    private int maxAffordable(Bot bot, RecipeName recipe, int cap) {
        if (cap <= 0 || !available.contains(recipe)) {
            return 0;
        }

        IAccessContainer<ResourceName, Integer> cost = bot.recipeCost(recipe);
        int max = cap;

        for (ResourceName resource : ResourceName.values()) {
            Integer perUnit = cost.get(resource);
            if (perUnit == null || perUnit <= 0) {
                continue;
            }
            int have = wallet.get(resource);
            int affordableUnits = have / perUnit;
            if (affordableUnits < max) {
                max = affordableUnits;
            }
            if (max <= 0) {
                return 0;
            }
        }

        return max;
    }
}
