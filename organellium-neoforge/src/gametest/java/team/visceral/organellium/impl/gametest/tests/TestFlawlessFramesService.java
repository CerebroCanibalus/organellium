package team.visceral.organellium.impl.gametest.tests;

import team.visceral.organellium.api.service.FlawlessFramesService;
import team.visceral.organellium.impl.gametest.content.TestRegistry;

import java.util.function.Consumer;
import java.util.function.Function;

public class TestFlawlessFramesService implements FlawlessFramesService {
    @Override
    public void acceptController(Function<String, Consumer<Boolean>> controller) {
        if (TestRegistry.IS_AUTOMATED_TEST_RUN) {
            controller.apply("organellium").accept(true);
        }
    }
}
