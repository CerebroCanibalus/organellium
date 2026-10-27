// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.ticket;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("AsyncTicket")
class AsyncTicketTest {

    @Test
    @DisplayName("single-consumption ticket fires callback once")
    void singleConsumption() {
        AtomicInteger fired = new AtomicInteger();
        AsyncTicket t = new AsyncTicket(TicketType.EXTERNAL, "src", fired::incrementAndGet);
        assertEquals(1, t.consumptions());
        t.consumeCallback();
        assertEquals(1, fired.get());
    }

    @Test
    @DisplayName("multi-consumption ticket fires only after N consumptions")
    void multiConsumption() {
        AtomicInteger fired = new AtomicInteger();
        AsyncTicket t = new AsyncTicket(TicketType.DEPENDENCY, "src", fired::incrementAndGet, 3);
        assertEquals(3, t.consumptions());
        t.consumeCallback();
        assertEquals(0, fired.get(), "should not fire after 1/3");
        t.consumeCallback();
        assertEquals(0, fired.get(), "should not fire after 2/3");
        t.consumeCallback();
        assertEquals(1, fired.get(), "should fire after 3/3");
    }

    @Test
    @DisplayName("consumeCallbackMany consumes N at once")
    void consumeMany() {
        AtomicInteger fired = new AtomicInteger();
        AsyncTicket t = new AsyncTicket(TicketType.EXTERNAL, "src", fired::incrementAndGet, 5);
        t.consumeCallbackMany(5);
        assertEquals(1, fired.get());
    }

    @Test
    @DisplayName("underflow on consumeCallback throws AssertionError")
    void underflow() {
        AtomicInteger fired = new AtomicInteger();
        AsyncTicket t = new AsyncTicket(TicketType.EXTERNAL, "src", fired::incrementAndGet);
        t.consumeCallback();
        assertThrows(AssertionError.class, t::consumeCallback);
    }

    @Test
    @DisplayName("callback exception does not propagate")
    void callbackThrows() {
        AsyncTicket t = new AsyncTicket(TicketType.EXTERNAL, "src", () -> {
            throw new RuntimeException("boom");
        });
        // Should not throw.
        t.consumeCallback();
    }
}