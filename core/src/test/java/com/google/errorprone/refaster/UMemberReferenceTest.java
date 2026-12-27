/*
 * Copyright 2026 The Error Prone Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.errorprone.refaster;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.testing.SerializableTester;
import com.sun.source.tree.MemberReferenceTree.ReferenceMode;
import com.sun.tools.javac.tree.JCTree.JCMemberReference;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/// Tests for [UMemberReference].
@RunWith(JUnit4.class)
public class UMemberReferenceTest extends AbstractUTreeTest {
  @Test
  public void serialization() {
    SerializableTester.reserializeAndAssert(
        fooConcat(
            UMethodType.create(
                UClassType.create("java.lang.String"), UClassType.create("java.lang.String"))));
  }

  /// Rules compiled by older Error Prone versions do not specify the type of the referenced method.
  @Test
  public void absentMemberTypeUnifiesWithAnyOverload() {
    UMemberReference template = fooConcat(/* memberType= */ null);
    assertUnifiesAndInlines("\"foo\"::concat", template);

    JCMemberReference tree = (JCMemberReference) parseExpression("\"foo\"::concat");
    tree.sym = inliner.symtab().autoCloseableClose;
    assertThat(template.unify(tree, unifier).findFirst()).isPresent();
  }

  private static UMemberReference fooConcat(@Nullable UType memberType) {
    return UMemberReference.create(
        ReferenceMode.INVOKE,
        ULiteral.stringLit("foo"),
        "concat",
        /* typeArguments= */ null,
        memberType);
  }
}
