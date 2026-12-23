package com.stocks.options.market;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * The conditions options are priced in, as each player has set them for themselves: one learner raising the rate
 * reprices their own board and nobody else's. Each trader's conditions are one value swapped as a whole, so a reader
 * always sees a rate and a fear that were set together. Kept in memory: a restart puts everyone back to normal.
 */
@Component
public class Economy {

    /**
     * @param rate what money earns without risk, per year: 0.065 = 6.5%. Higher makes calls dearer and puts cheaper,
     *             because buying later instead of now leaves your money in the bank longer.
     * @param fear how nervous the market is, as a multiple of the usual volatility: 0.5 to 3. Every option costs more
     *             when people expect big moves. Real markets publish this as a "fear index" (VIX, India VIX).
     */
    public record Conditions(double rate, double fear) {
        public static final Conditions NORMAL = new Conditions(0.065, 1);

        public Conditions {
            if (!(rate >= 0 && rate <= 0.2)) throw new IllegalArgumentException("the rate must be between 0% and 20%");
            if (!(fear >= 0.5 && fear <= 3)) throw new IllegalArgumentException("fear must be between 0.5 and 3 times the usual");
        }
    }

    private final Map<String, Conditions> byTrader = new ConcurrentHashMap<>();

    public Conditions now(String trader) {
        return byTrader.getOrDefault(trader, Conditions.NORMAL);
    }

    public Conditions set(String trader, Conditions conditions) {
        if (conditions.equals(Conditions.NORMAL)) byTrader.remove(trader); // normal is what nobody has to store
        else byTrader.put(trader, conditions);
        return conditions;
    }
}
