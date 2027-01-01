/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.session.commits
import org.junit.jupiter.api.Test

class GitCommandsTest {
    @Test
    fun `detects git commit or push anywhere in a command list`() {
        val committing =
            listOf(
                "git commit -m done",
                "git add . && git commit --all --message 'one two'",
                "cd app; git -C ../lib -c user.name=a push origin HEAD",
                "GIT_AUTHOR_NAME=a /usr/bin/git push",
                "if git diff --quiet; then :; else git commit -am x; fi",
                "(git commit -m x) 2> out.log",
                "echo \"$(git push 2>&1)\"",
                "time git --no-pager commit",
            )

        assertThat(committing.filterNot(::commits)).isEmpty()
    }

    @Test
    fun `ignores mentions of commit or push outside git and commands that fail to parse completely`() {
        val other =
            listOf(
                "git status",
                "git log --grep commit",
                "git stash push",
                "echo git commit",
                "git commit -m 'unfinished",
                "bash -c 'git commit -m x'",
                "./gradlew commit push",
                "git -C commit status",
            )

        assertThat(other.filter(::commits)).isEmpty()
    }
}
