// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.chunk.compile.executor;

import team.visceral.organellium.render.chunk.compile.ChunkBuildContext;
import team.visceral.organellium.common.util.task.CancellationToken;

public interface ChunkJob extends CancellationToken {
    void execute(ChunkBuildContext context);

    boolean isStarted();
}
