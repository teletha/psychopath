/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License").
 * You may not use this file except in compliance with the License.
 * You may obtain a copy of the License at:
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath.operation;

import org.junit.jupiter.api.Test;

import psychopath.Directory;
import psychopath.LocationTestHelper;

class TrackDeletingProgressTest extends LocationTestHelper {

    @Test
    void finalProgressReachesTotals() {
        Directory dir = locateDirectory("dir", root -> {
            root.file("a", "aaa");
            root.file("b", "bbbb");
        });
        long total = dir.file("a").size() + dir.file("b").size();
        int[] files = {-1};
        long[] bytes = {-1};

        dir.trackDeleting().to(progress -> {
            files[0] = progress.completedFiles();
            bytes[0] = progress.completedSize();
        });

        assert files[0] == 2;
        assert bytes[0] == total;
    }
}
