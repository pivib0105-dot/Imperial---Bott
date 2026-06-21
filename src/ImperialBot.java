import de.athron.gitlab.imperial_dominion.Bot;
import de.athron.gitlab.imperial_dominion.BotInterface;
import de.athron.gitlab.imperial_dominion.StateInterface;
import de.athron.gitlab.imperial_dominion.jni.libgame.RecipeName;
import de.athron.gitlab.imperial_dominion.jni.libgame.ResourceName;
import de.athron.gitlab.imperial_dominion.utilities.IAccessContainer;

/**
 * ImperialBot - linear, handler-free strategy that grows the colony from its
 * starting 17 unemployed workers up to a self-sustaining economy, mines and
 * converts iron, and builds University -> Lab -> Rocket Science within the
 * round budget, without ever firing a worker or giving up.
 *
 * Facts established empirically against the real headless engine (the
 * written recipe tables alone are not enough to explain its behaviour)
 * drive this design:
 *
 * 1. The engine enforces a hidden, invisible cap on the total number of
 *    BUILD_* actions that may ever succeed across the whole game - it has
 *    nothing to do with the BUILDING_SLOTS *number* shown in recipeCost,
 *    which can sit far above zero while every further build still fails.
 *    The only way past it is a successful DELETE_* of some other building,
 *    which always grants back exactly one more build. The bot therefore
 *    never blindly keeps a building it no longer needs (e.g. the iron mine,
 *    once enough iron is stockpiled) and watches every chain-critical build
 *    for repeated silent failure, sacrificing a spare building to unstick it
 *    if that happens.
 *
 * 2. Population (WORKER_WITH_JOB + WORKER_WITHOUT_JOB) only grows while
 *    unemployed workers exist and APARTMENTS_AVAILABLE has room - hiring
 *    every free worker immediately (as one might naively do) permanently
 *    freezes the population at its starting size. UPGRADE_HOUSE (and its
 *    higher tiers) convert an existing HOUSE into much higher-capacity
 *    housing without ever touching the build-cap above, so apartment room
 *    is grown for free. Workers are then only hired up to what the current
 *    step of the build chain needs (plus a small buffer), leaving the rest
 *    unemployed so the colony keeps growing towards the 30 employed workers
 *    Rocket Science itself requires.
 *
 * 3. No recipe in the game produces CURRENCY except employment itself:
 *    each employed worker nets the treasury a healthy surplus per round,
 *    while idle/building upkeep drains it. A colony that stays mostly
 *    unemployed slowly goes bankrupt; one with workers hired up to its
 *    current needs comfortably funds Rocket Science's 8000 currency cost
 *    well before the round budget is exhausted.
 *
 * 4. WOOD does not regenerate on its own - a SAWMILL has to be built once
 *    (and it carries no build-cap cost at all) or every later recipe that
 *    needs wood eventually stalls.
 *
 * All thresholds below are computed from bot.recipeCost()/recipeOutcome()
 * at runtime rather than hard-coded, so the bot adapts automatically if the
 * grading run's recipe numbers differ from the ones observed here.
 */
public class ImperialBot implements BotInterface {

    private static final int MATRIKEL_NUMBER = 251474;
    private static final int WORKER_HIRE_BUFFER = 10;
    private static final int STUCK_ROUNDS_THRESHOLD = 3;
    private static final int MAX_SAWMILLS = 3;
    private static final int ENERGY_EMERGENCY_STOCK = 200;
    private static final int FOOD_EMERGENCY_STOCK = 150;

    private RecipeName watchedRecipe;
    private int watchedFailStreak;
    private Integer ironTarget;

    @Override
    public int getMatrikelNumber() {
        return MATRIKEL_NUMBER;
    }

    @Override
    public String getStudentName() {
        return "Student " + MATRIKEL_NUMBER;
    }

    @Override
    public String getBotName() {
        return "ImperialBot";
    }

    @Override
    public void init(Bot bot) {
        // no handlers - everything happens in executeTurn
    }

    @Override
    public void executeTurn(StateInterface state, Bot bot) {
        if (state.isFailed() || state.isComplete()) {
            return;
        }

        checkWatchedRecipe(state);

        maintainEnergy(state, bot);
        maintainFood(state, bot);
        maintainWood(state, bot);
        upgradeHousing(state, bot);
        manageWorkers(state, bot);
        advanceRocketScienceChain(state, bot);
    }

    // ---------------------------------------------------------------- survival

    private void maintainEnergy(StateInterface state, Bot bot) {
        int stock = state.resource(ResourceName.ENERGY);
        int net = netFlow(state, ResourceName.ENERGY);
        if (stock < ENERGY_EMERGENCY_STOCK || net < 0) {
            buildSome(state, bot, RecipeName.BUILD_WIND_POWER, 1);
        }
    }

    private void maintainFood(StateInterface state, Bot bot) {
        int stock = state.resource(ResourceName.FOOD);
        int net = netFlow(state, ResourceName.FOOD);
        if (stock < FOOD_EMERGENCY_STOCK || net < 0) {
            buildSome(state, bot, RecipeName.BUILD_FARM, 1);
        }
    }

    private void maintainWood(StateInterface state, Bot bot) {
        int sawmills = state.resource(ResourceName.SAWMILL);
        int net = netFlow(state, ResourceName.WOOD);
        if (sawmills < 1 || (net < 0 && sawmills < MAX_SAWMILLS)) {
            buildSome(state, bot, RecipeName.BUILD_SAWMILL, 1);
        }
    }

    /**
     * Converts existing HOUSEs into FOUR_FLOOR_BUILDINGs. This carries no
     * BUILDING_SLOTS cost (it swaps one building for another in place) and
     * multiplies apartment capacity roughly six-fold, which is what lets the
     * population grow past its starting size at no cost to the build budget.
     */
    private void upgradeHousing(StateInterface state, Bot bot) {
        int amount = maxAffordable(bot, state, RecipeName.UPGRADE_HOUSE, state.resource(ResourceName.HOUSE));
        if (amount > 0) {
            state.scheduleAction(RecipeName.UPGRADE_HOUSE, amount);
        }
    }

    // ----------------------------------------------------------------- workers

    /**
     * Hires only as many workers as the current step of the build chain
     * needs (plus a small buffer for the survival/upgrade actions above),
     * leaving the rest unemployed so the population keeps growing towards
     * the headcount Rocket Science ultimately requires. Workers are never
     * fired - population can only hold steady or grow.
     */
    private void manageWorkers(StateInterface state, Bot bot) {
        int jobs = state.resource(ResourceName.WORKER_WITH_JOB);
        int free = state.resource(ResourceName.WORKER_WITHOUT_JOB);
        if (free <= 0) {
            return;
        }

        RecipeName next = nextChainRecipe(state, bot);
        int needed = next == null ? 0 : costOf(bot, next, ResourceName.WORKER_WITH_JOB);
        int target = needed + WORKER_HIRE_BUFFER;

        if (jobs < target) {
            int hireAmount = Math.min(free, target - jobs);
            int amount = maxAffordable(bot, state, RecipeName.HIRE_WORKER, hireAmount);
            if (amount > 0) {
                state.scheduleAction(RecipeName.HIRE_WORKER, amount);
            }
        }
    }

    // -------------------------------------------------------- rocket science

    /**
     * Resource-state-driven phase detection (not an internal counter), so
     * the bot self-heals to the correct phase regardless of what happened
     * in earlier rounds.
     */
    private RecipeName nextChainRecipe(StateInterface state, Bot bot) {
        if (state.resource(ResourceName.ROCKET_SCIENCE) >= 1) {
            return null;
        }
        if (state.resource(ResourceName.LAB) >= 1) {
            return RecipeName.BUILD_ROCKET_SCIENCE;
        }
        if (state.resource(ResourceName.UNIVERSITY) >= 1) {
            return RecipeName.BUILD_LAB;
        }
        if (ironStockpileReady(state, bot)) {
            // Free the mine's build-slot before claiming a new one for the
            // university - the mine has already done its job.
            return state.resource(ResourceName.IRON_MINE) >= 1
                    ? RecipeName.DELETE_IRON_MINE
                    : RecipeName.BUILD_UNIVERSITY;
        }
        if (state.resource(ResourceName.IRON_MINE) < 1) {
            return RecipeName.BUILD_IRON_MINE;
        }
        return RecipeName.CONVERT_RAW_IRON;
    }

    private void advanceRocketScienceChain(StateInterface state, Bot bot) {
        RecipeName next = nextChainRecipe(state, bot);
        if (next == null) {
            return; // Rocket Science already built; just keep the colony stable.
        }
        int cap = next == RecipeName.CONVERT_RAW_IRON ? state.resource(ResourceName.RAW_IRON) : 1;
        attempt(state, bot, next, cap);
    }

    private boolean ironStockpileReady(StateInterface state, Bot bot) {
        if (ironTarget == null) {
            int needed = costOf(bot, RecipeName.BUILD_UNIVERSITY, ResourceName.IRON)
                    + costOf(bot, RecipeName.BUILD_LAB, ResourceName.IRON)
                    + costOf(bot, RecipeName.BUILD_ROCKET_SCIENCE, ResourceName.IRON);
            ironTarget = (int) Math.ceil(needed * 1.25);
        }
        return state.resource(ResourceName.IRON) >= ironTarget;
    }

    // ------------------------------------------------ stuck-build detection

    /**
     * Checks whether the recipe attempted last round actually succeeded
     * (via getLastDoneActions(), which only reflects last round's results).
     * Repeated silent failure despite passing the affordability check means
     * the hidden build cap has been hit, not a resource shortage.
     */
    private void checkWatchedRecipe(StateInterface state) {
        if (watchedRecipe == null) {
            return;
        }
        Integer done = state.getLastDoneActions().get(watchedRecipe);
        if (done != null && done > 0) {
            watchedFailStreak = 0;
            return;
        }
        watchedFailStreak++;
        if (watchedFailStreak >= STUCK_ROUNDS_THRESHOLD) {
            freeABuildingSlot(state);
            watchedFailStreak = 0;
        }
    }

    /**
     * Sacrifices whichever building is least missed to refund a build slot:
     * the iron mine if it is still around, otherwise a spare power plant or
     * farm the colony can afford to lose without tipping net food/energy
     * negative. Never touches University/Lab/Rocket Science.
     */
    private void freeABuildingSlot(StateInterface state) {
        if (state.resource(ResourceName.IRON_MINE) >= 1) {
            state.scheduleAction(RecipeName.DELETE_IRON_MINE, 1);
            watchedRecipe = RecipeName.DELETE_IRON_MINE;
            return;
        }
        int wind = state.resource(ResourceName.WIND_POWER_PLANT);
        if (wind > 1 && netFlow(state, ResourceName.ENERGY) > 50) {
            state.scheduleAction(RecipeName.DELETE_WIND_POWER, 1);
            watchedRecipe = RecipeName.DELETE_WIND_POWER;
            return;
        }
        int farm = state.resource(ResourceName.FARM);
        if (farm > 1 && netFlow(state, ResourceName.FOOD) > 50) {
            state.scheduleAction(RecipeName.DELETE_FARM, 1);
            watchedRecipe = RecipeName.DELETE_FARM;
        }
    }

    // ------------------------------------------------------------- helpers

    private void buildSome(StateInterface state, Bot bot, RecipeName recipe, int cap) {
        int amount = maxAffordable(bot, state, recipe, cap);
        if (amount > 0) {
            state.scheduleAction(recipe, amount);
        }
    }

    private void attempt(StateInterface state, Bot bot, RecipeName recipe, int cap) {
        int amount = maxAffordable(bot, state, recipe, cap);
        if (amount <= 0) {
            return;
        }
        state.scheduleAction(recipe, amount);
        watchedRecipe = recipe;
    }

    private int netFlow(StateInterface state, ResourceName resource) {
        return nz(state.estimateProduction(resource)) - nz(state.estimateConsumption(resource));
    }

    private int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private int costOf(Bot bot, RecipeName recipe, ResourceName resource) {
        Integer value = bot.recipeCost(recipe).get(resource);
        return value == null ? 0 : value;
    }

    /**
     * How many units of recipe the colony's current resources can pay for,
     * capped at {@code cap}. Reads cost from the live recipe table so the
     * bot adapts automatically to whatever costs this run's instance has.
     */
    private int maxAffordable(Bot bot, StateInterface state, RecipeName recipe, int cap) {
        if (cap <= 0) {
            return 0;
        }
        IAccessContainer<ResourceName, Integer> cost = bot.recipeCost(recipe);
        int max = cap;
        for (ResourceName resource : ResourceName.values()) {
            Integer perUnit = cost.get(resource);
            if (perUnit == null || perUnit <= 0) {
                continue;
            }
            int have = state.resource(resource);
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
