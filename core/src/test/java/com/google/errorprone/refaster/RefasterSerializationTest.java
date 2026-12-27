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
  /// [UNewClass] has since gained a field.
  @Test
  public void errorProneOptionsLoadsConstructorInvocationCompiledByOlderVersion() throws Exception {
    // The gzipped and Base64-encoded result of serializing the rule below using Error Prone 2.53.0.
    var serializedRule =
        """
        H4sIAAAAAAAA/5VWXWgcVRS+mSahadoYNyQBiUYwrVk3O0PTHymhwWjTZnESMdmGQsR4M3t3O/HO3OmdOzERjAWL
        RQX1weaxPgg+CYIoiK0viqAvRYo/DyoW9E38KYgYROu5d/42TWXGfZidvfd+557zfd857Fs/ozafo0MWc/QGYw1K
        dMI54x5nLtE5qWNfEK5PBILNYxqQxdloaTagZHO69cdO5+8NDbWbqAvXYblKHI9iQXyBiiYENcKgBrw6zIUvSokl
        jIrjBAIvUWLavhgzUSd2XSawsJkLyPvzIB+i2PerrAIA7FpkGnsQ57YlUmecJFmcQeuoxUR9ZwJM7bpNavGOQgtU
        MJfxCjYodhvGnOC224AgBd+GQ0mQGewQGWeHifaINY/MY27LBMLgqxyVMshrpuzo2aP/fLfw7n4NoVUPiD/chA0r
        1aNK9S0cDc0RuJXaT5PaccYdFH001LKAdhJKHOIKqKdnoamgR5aWIc7YqhfweEOXG3q08eqVU693+0WqcoFgLZDP
        WG4jTK56nPg+KBYTdW76+x8G2Ph1ZYdmRSVRmol2kQQi0EizxulNRnyTcTK9ADTpT7ETvBHIcqugBZQ8nMcsoTt2
        cSIC7kqgQPsyE5DnAHU7B92q24Q3Ua+ICt++Ca7Yn8Hkdv56T22Kz65uHpR6cHRvBj5GHbl8sfLMB6PrsaMO5XDU
        9t45PbC8cfjsy5c0WdjOGjiqAbFlLXtyR4Uw/2lTkL/1SbJ2U8tFRjRR+4r0lOKuF/wqvzskMH3zsxlNvXnStGEB
        02NvXLlwrXfqjuh+260JNKh09wPX8FnALWIITohRhcfQw3AAkmlTyYS5ZOsQ33W18ET/+RPn5kP17stCpfIPfjzy
        5rXOcgQcygLKTB/7emX4xp/9FaX5Okd3ShCUpIcl6bIkPSkpVqGgLuhK58CkGzjNm55AXXPV2crMiUWzUp2cnTAF
        QpKHPmD/QH72Q3tBUzzwzrPv3fhJ+1bx31MPKF17NJ7E0QQuZbVhOJblEB6LBnA8AJJWK2ZxliT03L6O8uDpD1/J
        yzVAyIj20UtF2h33V34e0szd8ffb77J1GnaXBfMvTn9HjvTTOOS1A9cfH/0Ca6FY3amU4RkVsj1tGvlSTh49N223
        qN+d4RZHo/kFniFPKUp3T50vbB6553cNtZmoA2/RBRYseeZBVlvLIXOo0TFiUZC5h7gWZT5UlLaJDLobZrhdgyuk
        g3i0cmtPDGdpG9fwyZe/LbFvrIuSUwkeUHx5UuqD/9PyFZna4ufHXyzfzd4OZ44b/XnYK/NknklWCFVnY/EzB0Ua
        +YWvfn1+I/hlKjTv3iygwpRKpT8+HbzwV1KdurgoHyO3MFDilT51bqjp9FYvlQVqlf9n5Pu4WvgXHH0aSUoKAAA=
        """;
    var rulePath = tempFolder.newFile().toPath();
    try (var in =
        new GZIPInputStream(
            new ByteArrayInputStream(Base64.getMimeDecoder().decode(serializedRule)))) {
      Files.write(rulePath, in.readAllBytes());
    }

    var stringType = UClassType.create("java.lang.String");
    assertThat(loadRefasterRule(rulePath).get())
        .isEqualTo(
            RefasterRule.create(
                "Rule",
                ImmutableList.of(),
                ImmutableList.of(
                    ExpressionTemplate.create(
                        UNewClass.create(UClassIdent.create("java.lang.String")), stringType)),
                ImmutableList.of(ExpressionTemplate.create(ULiteral.stringLit(""), stringType)),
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
