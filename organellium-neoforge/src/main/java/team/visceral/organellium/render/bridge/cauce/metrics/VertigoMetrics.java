// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.metrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * W1 VERTIGO — telemetría anti-autoengaño.
 *
 * <p>Mide si VERTIGO hace lo que dice: (a) que el reordenado SE EJECUTE
 * (si {@code sortsApplied == 0}, VERTIGO fue no-op en la sesión — el umbral
 * minQueue nunca se superó y cualquier "mejora" sería ilusión), y (b) que el
 * ORDEN de submission realmente priorice la vertical (distribución de |dy|
 * al momento de aceptar cada build).</p>
 *
 * <p><b>Protocolo A/B honesto</b> (misma seed, mismo trayecto, teleport a
 * zona no visitada):</p>
 * <ol>
 *   <li>{@code /organellium cauce vertigo off} → {@code ... reset} → escenario → {@code ... report}</li>
 *   <li>{@code /organellium cauce vertigo on} → {@code ... reset} → mismo escenario → {@code ... report}</li>
 *   <li>Comparar p50/p90 de |dy| y % near-Y. Si ON no baja la distribución
 *       frente a OFF, VERTIGO NO funciona — documentarlo tal cual.</li>
 * </ol>
 *
 * <p>Limitación declarada: medimos dy en SUBMISSION (el punto que VERTIGO
 * controla). La lane BUILD tiene N workers — el orden de COMPLETION puede
 * intercalarse. Si submission mejora pero completion no, es saturación de
 * workers, y el reporte lo dejará ver al comparar ambos.</p>
 */
public final class VertigoMetrics {

    /** Cap de muestras |dy| — los primeros samples capturan el flood inicial. */
    private static final int MAX_SAMPLES = 8192;

    private static final VertigoMetrics INSTANCE = new VertigoMetrics();

    public static VertigoMetrics getInstance() {
        return INSTANCE;
    }

    // --- Actividad del mecanismo (prueba de que corrió) ---
    private final LongAdder sortApplications = new LongAdder();
    private final LongAdder sectionsReordered = new LongAdder();
    private final AtomicLong largestQueueSorted = new AtomicLong();

    // --- Efecto en el orden de submission ---
    private final LongAdder submissionsTotal = new LongAdder();
    private final LongAdder submissionsNearY = new LongAdder();
    private final List<Double> dySamples = Collections.synchronizedList(new ArrayList<>());
    private final AtomicLong firstNearYPosition = new AtomicLong();

    // --- Completion (para comparar contra submission) ---
    private final LongAdder completionsTotal = new LongAdder();
    private final List<Double> completionDySamples = Collections.synchronizedList(new ArrayList<>());

    private VertigoMetrics() {
    }

    /** Called by VertigoPriority when a queue was actually sorted. */
    public void recordSortApplied(int queueSize) {
        sortApplications.increment();
        sectionsReordered.add(queueSize);
        largestQueueSorted.accumulateAndGet(queueSize, Math::max);
    }

    /** Called when a build task is ACCEPTED for execution (either path). */
    public void recordSubmitted(double sectionCenterY, double cameraY) {
        double dy = Math.abs(sectionCenterY - cameraY);
        submissionsTotal.increment();
        if (dy <= 32.0) {
            submissionsNearY.increment();
firstNearYPosition.compareAndSet(0, submissionsTotal.sum());
        }
        if (dySamples.size() < MAX_SAMPLES) {
            dySamples.add(dy);
        }
    }

    /** Called when a build output is delivered back (completion). */
    public void recordCompleted(double sectionCenterY, double cameraY) {
        completionsTotal.increment();
        if (completionDySamples.size() < MAX_SAMPLES) {
            synchronized (completionDySamples) {
                completionDySamples.add(Math.abs(sectionCenterY - cameraY));
            }
        }
    }

    public String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("== VERTIGO metrics ==\n");
        sb.append("sorts applied: ").append(sortApplications.sum())
                .append(" | sections reordered: ").append(sectionsReordered.sum())
                .append(" | largest queue sorted: ").append(largestQueueSorted.get()).append('\n');
        if (sortApplications.sum() == 0) {
            sb.append(">> VERTIGO NO-OP en esta ventana (ninguna cola superó minQueue) <<\n");
        }
        appendDistribution(sb, "SUBMIT ", submissionsTotal, submissionsNearY, dySamples);
        appendDistribution(sb, "COMPLETE", completionsTotal, null, completionDySamples);
        return sb.toString();
    }

    private void appendDistribution(StringBuilder sb, String label, LongAdder total,
                                    LongAdder nearY, List<Double> samples) {
        List<Double> snapshot;
        synchronized (samples) {
            snapshot = new ArrayList<>(samples);
        }
        if (snapshot.isEmpty()) {
            sb.append(label).append(": sin muestras\n");
            return;
        }
        Collections.sort(snapshot);
        int n = snapshot.size();
        double p50 = snapshot.get(n / 2);
        double p90 = snapshot.get((int) (n * 0.9));
        double max = snapshot.get(n - 1);
        sb.append(label).append(": n=").append(total.sum())
                .append(" | p50=").append(String.format("%.1f", p50))
                .append(" p90=").append(String.format("%.1f", p90))
                .append(" max=").append(String.format("%.1f", max)).append(" bloques");
        if (nearY != null && total.sum() > 0) {
            sb.append(" | near-Y(d<=32): ")
                    .append(String.format("%.1f%%", 100.0 * nearY.sum() / total.sum()));
            long first = firstNearYPosition.get();
            if (first > 0) {
                sb.append(" | 1ra near-Y en pos ").append(first);
            }
        }
        sb.append('\n');
    }

    public void reset() {
        sortApplications.reset();
        sectionsReordered.reset();
        largestQueueSorted.set(0);
        submissionsTotal.reset();
        submissionsNearY.reset();
        firstNearYPosition.set(0);
        completionsTotal.reset();
        dySamples.clear();
        completionDySamples.clear();
    }
}
