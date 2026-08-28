// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.compile.executor;

import team.visceral.organellium.impl.render.chunk.compile.ChunkBuildContext;
import team.visceral.organellium.impl.util.task.CancellationToken;

public interface ChunkJob extends CancellationToken {
    void execute(ChunkBuildContext context);

    boolean isStarted();
}
