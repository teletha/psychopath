/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath;

import javax.lang.model.SourceVersion;

public class Project extends bee.api.Project {

    {
        product("io.github.teletha", "psychopath", ref("version.txt"));
        require(SourceVersion.latest(), SourceVersion.RELEASE_25);

        require("io.github.teletha", "sinobu");
        // Keep the Java API version aligned with the native version in SevenZipRuntime.
        require("net.sf.sevenzipjbinding", "sevenzipjbinding", "26.06-2.3");
        require("io.github.teletha", "antibug").atTest();
        require("com.google.jimfs", "jimfs").atTest();
    }
}
