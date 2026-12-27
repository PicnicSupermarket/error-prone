/*
 * Copyright 2026 The Error Prone Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.errorprone.refaster;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.file.Files.newInputStream;
import static java.nio.file.Files.newOutputStream;
import static org.junit.Assert.assertThrows;

import com.google.common.base.Optional;
import com.google.common.base.Supplier;
import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.reflect.ClassPath;
import com.google.common.reflect.ClassPath.ClassInfo;
import com.google.errorprone.CodeTransformer;
import com.google.errorprone.CompositeCodeTransformer;
import com.google.errorprone.DescriptionListener;
import com.google.errorprone.ErrorProneOptions;
import com.sun.source.tree.MemberReferenceTree.ReferenceMode;
import com.sun.source.util.TreePath;
import com.sun.tools.javac.util.Context;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InvalidClassException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.lang.annotation.Annotation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/// Serialization compatibility tests for Refaster classes.
@RunWith(JUnit4.class)
public final class RefasterSerializationTest {
  /// AutoValue's `@Memoized` extension does not copy `serialVersionUID` onto the leaf subclass.
  private static final ImmutableSet<String> MEMOIZED_AUTOVALUE_SUBCLASSES =
      ImmutableSet.of(
          "com.google.errorprone.refaster.AutoValue_UFreeIdent",
          "com.google.errorprone.refaster.AutoValue_ULocalVarIdent");

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void allSerializableRefasterClassesHaveZeroSerialVersionUid() throws Exception {
    var refasterLocation = RefasterRule.class.getProtectionDomain().getCodeSource().getLocation();
    var classPath = ClassPath.from(RefasterRule.class.getClassLoader());
    int checked = 0;
    var nonZero = new ArrayList<String>();
    for (ClassInfo info : classPath.getAllClasses()) {
      if (!info.getPackageName().startsWith("com.google.errorprone.refaster")) {
        continue;
      }
      Class<?> clazz = Class.forName(info.getName(), false, RefasterRule.class.getClassLoader());
      var codeSource = clazz.getProtectionDomain().getCodeSource();
      if (codeSource == null || !Objects.equals(refasterLocation, codeSource.getLocation())) {
        continue;
      }
      if (!Serializable.class.isAssignableFrom(clazz)
          || clazz.isInterface()
          || clazz.isEnum()
          || clazz.isRecord()
          || clazz.isAnonymousClass()
          || Throwable.class.isAssignableFrom(clazz)
          || MEMOIZED_AUTOVALUE_SUBCLASSES.contains(clazz.getName())) {
        continue;
      }
      checked++;
      long suid = ObjectStreamClass.lookup(clazz).getSerialVersionUID();
      if (suid != 0L) {
        nonZero.add(clazz.getName() + "=" + suid);
      }
    }
    assertThat(checked).isGreaterThan(100);
    assertThat(nonZero).isEmpty();
  }

  @Test
  public void errorProneOptionsLoadsRefasterRuleWithDifferentSerialVersionUids() throws Exception {
    var rulePath = tempFolder.newFile().toPath();
    var template =
        ExpressionTemplate.create(
            UMethodInvocation.create(
                UMemberSelect.create(UFreeIdent.create("x"), "toString", UPrimitiveType.VOID),
                ULiteral.nullLit()),
            UPrimitiveType.VOID);
    var transformer =
        CompositeCodeTransformer.compose(
            RefasterRule.create(
                "com.example.TestRule",
                ImmutableList.of(),
                ImmutableList.of(template),
                ImmutableList.of(template),
                ImmutableClassToInstanceMap.of()));

    try (var oos =
        new ObjectOutputStream(newOutputStream(rulePath)) {
          boolean rewriteNextLong;
          int rewrittenCount;

          @Override
          protected void writeClassDescriptor(ObjectStreamClass desc) throws IOException {
            if (desc.getName().startsWith("com.google.errorprone.refaster.")
                && !desc.forClass().isRecord()
                && !desc.forClass().isEnum()) {
              rewriteNextLong = true;
            }
            super.writeClassDescriptor(desc);
            rewriteNextLong = false;
          }

          @Override
          public void writeLong(long val) throws IOException {
            if (rewriteNextLong) {
              rewriteNextLong = false;
              rewrittenCount++;
              super.writeLong(val ^ 0x123456789abcdefL);
            } else {
              super.writeLong(val);
            }
          }
        }) {
      oos.writeObject(transformer);
      assertThat(oos.rewrittenCount).isGreaterThan(5);
    }

    try (var plainOis = new ObjectInputStream(newInputStream(rulePath))) {
      assertThrows(InvalidClassException.class, plainOis::readObject);
    }

    assertThat(loadRefasterRule(rulePath).get()).isEqualTo(transformer);
  }

  /// Verifies that a rule compiled by Error Prone 2.53.0 can still be loaded, even though
  /// [UMemberReference] and [UNewClass] have since gained a field.
  @Test
  public void errorProneOptionsLoadsRuleCompiledByOlderVersion() throws Exception {
    // The gzipped and Base64-encoded result of serializing the rule below using Error Prone 2.53.0.
    var serializedRule =
        """
        H4sIAAAAAAAA/5VWXWgcVRS+mSRL81djQhqQaArGNnGTGZq0lRATjO3WLM5GTDZpIWKc3b27mXhn7vTOnZgIxoLF
        qgUVsXlsHwTxQRBEQfxBaBH0pUjR+qBiQd/En4KIQbSeO7+bXeuM+zA7O/d+557zfd85s2/+hJpthg4VqSFXKK0Q
        LGPGKLMYNbHMcFmzOWbytMPpokYcvDznP5pzCN7ONf3QZvy1JaGUinZrZXicx4ZFNI5tjoZUCKp4QRW4NagJX4Tg
        IleyhuFwrUCwqtt8QkVtmmlSrnGdmoC8JwnyCNFsO0+zANDMIs5pFsS5pYDLlOEwi5NoEzWoaM9JRyN6WcelYMVF
        c9SlrmprmkI0s6LMc6abFQjSZeuwKQwyqxlYxGlUUQffsPCixnSRgBd8naF0DHnVlE2emvz726V3DkgIrVtA/OEq
        rFep7Fcq7+BoYB7DqUR/EpeOUWYg/yOhhiW0CxNsYJNDPd1LVQU9VFiFOBPrlsOCBVksyP7Cy5dPXOi0h4ibCwRr
        gHwmEhshs24xbNugWEDU6dx33/fRqeuuHaoVFURJKmrFIYSj4WqNo5OU4CRlIToANOmNsNOs4ohy86AFlDyYxCye
        O1oZ5g4zBZCjfbEJiH2AupWBbvk64VXUw/3C6xfBFQdimKznr+fENv/syvZBoQdD+2PwAWr8w/PZp94f3QwcdSiB
        o+p7Z6VvdevwqRc/kERhu0rgqArEFrV0JI4KYW5qU5C/6XG8UdNyvhFVlFoTnnK56wG/iu8WAYzu7HhGI28uqDo8
        0MjR1y6fu9Yzc5t/vm6WOOp3dbcdU7Gpw4pY4QxjJQ+XgQdhAyTT7Cbj5RKvQ3DWla7Hes88cHrRU+/uOFQkf/+l
        4devtY34wIE4oMj0ka/WBm/80Zt1Nd9k6HYBgpJkryRZlCSHJQUqdLkH7I7mQMZ0jOpFi6P22QVVXVaz+czctGoJ
        DvYA82PJmfesBQ1x39tPv3vjR+kbl/vuskPIxsPBFPanbzquBb2RLAbwhD98g+YP22wojq8woWf2tYz0r3z0UlKe
        AYKHpYtnh0hn0FvJeYgyN6feS92hy8TrrCLMviD9xgTpR3Hwq2PXHx39QpM8oTprx7kbMhU1jLgZDi/dNcuS+7vN
        W2JoPLnAOWwU4F2Gy5hhmB3Hz44+N3/xyFUJNUGLGbSEg/d3bYvVAF17hr9yAASNm0z/ZTsAngle2izqFbHUfjMr
        KHGS1mTwysdjW29cGl8RjIoYfZv+nKvtpNjMq5tIRNrLUeNs5rib2SBHqXt1U+dTwPPB/9lI2RIUuPz5sRdG9tK3
        vClWxVAHp5aK1zBx9waWih09UeTnr/7y7Jbz84zXEnfFAV1MOp3+/dP+c3+GrHlVikv6X2zpzRBx2R85cqf5RpOT
        MoufcLNvnznTtT1+528SalZRi7bDCfCgKPbcT0sbCWaMR8dRXCTgv25QlFAbWq7Oc626qN7143+6cDCOxaCGT778
        tUC/Lp4PiXSpsVzCJkOuaqnjqEn8jxT3GffBP0aryVvCCwAA
        """;
    var rulePath = tempFolder.newFile().toPath();
    try (var in =
        new GZIPInputStream(
            new ByteArrayInputStream(Base64.getMimeDecoder().decode(serializedRule)))) {
      Files.write(rulePath, in.readAllBytes());
    }

    var type = UClassType.create("java.lang.Object");
    var object = UClassIdent.create("java.lang.Object");
    assertThat(loadRefasterRule(rulePath).get())
        .isEqualTo(
            RefasterRule.create(
                "Rule",
                ImmutableList.of(),
                ImmutableList.of(
                    ExpressionTemplate.create(
                        UMemberReference.create(
                            ReferenceMode.NEW,
                            object,
                            "<init>",
                            /* typeArguments= */ null,
                            /* memberType= */ null),
                        type),
                    ExpressionTemplate.create(UNewClass.create(object), type)),
                ImmutableList.of(ExpressionTemplate.create(ULiteral.nullLit(), type)),
                ImmutableClassToInstanceMap.of()));
  }

  private static final class DummyRefasterTransformer implements CodeTransformer, Serializable {
    private static final long serialVersionUID = 0;

    final String value;

    DummyRefasterTransformer(String value) {
      this.value = value;
    }

    @Override
    public void apply(TreePath path, Context context, DescriptionListener listener) {
      throw new AssertionError();
    }

    @Override
    public ImmutableClassToInstanceMap<Annotation> annotations() {
      return ImmutableClassToInstanceMap.of();
    }
  }

  @Test
  public void errorProneOptionsRejectsRefasterClassWithMismatchedFields() throws Exception {
    var rulePath = tempFolder.newFile().toPath();
    try (var oos =
        new ObjectOutputStream(newOutputStream(rulePath)) {
          boolean inDummyDescriptor;
          boolean rewriteNextLong;
          boolean renamedField;

          @Override
          protected void writeClassDescriptor(ObjectStreamClass desc) throws IOException {
            if (desc.getName().equals(DummyRefasterTransformer.class.getName())) {
              inDummyDescriptor = true;
              rewriteNextLong = true;
            }
            super.writeClassDescriptor(desc);
            inDummyDescriptor = false;
            rewriteNextLong = false;
          }

          @Override
          public void writeLong(long val) throws IOException {
            if (rewriteNextLong) {
              rewriteNextLong = false;
              super.writeLong(val ^ 1L);
            } else {
              super.writeLong(val);
            }
          }

          @Override
          public void writeUTF(String str) throws IOException {
            if (inDummyDescriptor && str.equals("value")) {
              renamedField = true;
              super.writeUTF("other");
            } else {
              super.writeUTF(str);
            }
          }
        }) {
      oos.writeObject(new DummyRefasterTransformer("hello"));
      assertThat(oos.renamedField).isTrue();
    }

    var loader = loadRefasterRule(rulePath);
    var thrown = assertThrows(RuntimeException.class, loader::get);
    assertThat(thrown).hasCauseThat().isInstanceOf(InvalidClassException.class);
  }

  @SuppressWarnings("unchecked")
  private static Supplier<CodeTransformer> loadRefasterRule(Path rulePath) throws Exception {
    var options =
        ErrorProneOptions.processArgs(
            new String[] {"-XepPatchChecks:refaster:" + rulePath, "-XepPatchLocation:IN_PLACE"});
    var patchingOptionsMethod = ErrorProneOptions.class.getDeclaredMethod("patchingOptions");
    patchingOptionsMethod.setAccessible(true);
    Object patchingOptions = patchingOptionsMethod.invoke(options);
    var customRefactorerMethod = patchingOptions.getClass().getDeclaredMethod("customRefactorer");
    customRefactorerMethod.setAccessible(true);
    return ((Optional<Supplier<CodeTransformer>>) customRefactorerMethod.invoke(patchingOptions))
        .get();
  }
}
