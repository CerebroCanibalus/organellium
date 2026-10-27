// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.ticket;

/**
 * Classification of dependency {@link AsyncTicket}s on an {@code AsyncHolder}.
 *
 * <p>Inspired by FlowSched's {@code ItemTicket.TicketType} but trimmed to
 * the three cases that the FASE 1.C scheduler actually needs:</p>
 *
 * <ul>
 *   <li><b>DEPENDENCY</b>: an internal dependency on another holder's status
 *       (e.g. NOISE depends on BIOMES). Satisfied automatically by the
 *       scheduler when the source holder reaches the required status.</li>
 *   <li><b>EXTERNAL</b>: an external event (e.g. vanilla calls into the
 *       scheduler from a modded callback). Satisfied by an explicit
 *       {@code AsyncTicket.consumeCallback()} call from the source.</li>
 *   <li><b>INTERNAL</b>: a self-dependency (rare — used for "wait one tick").
 *       Satisfied by a {@code AsyncTicket} with a scheduled callback.</li>
 * </ul>
 */
public final class TicketType {

    /** Internal status dependency — satisfied when the source holder advances. */
    public static final TicketType DEPENDENCY = new TicketType("dependency");

    /** External event — satisfied by an explicit {@code consumeCallback()} call. */
    public static final TicketType EXTERNAL = new TicketType("external");

    /** Self-tick / timer — satisfied by a scheduled callback. */
    public static final TicketType INTERNAL = new TicketType("internal");

    private final String description;

    private TicketType(String description) {
        this.description = description;
    }

    public String description() {
        return description;
    }

    @Override
    public String toString() {
        return "TicketType{" + description + "}";
    }
}