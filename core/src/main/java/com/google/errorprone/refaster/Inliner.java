/*
 * Copyright 2013 The Error Prone Authors.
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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.errorprone.refaster.UTypeVar.TypeWithExpression;
import com.google.errorprone.util.ASTHelpers;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CatchTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreeScanner;
import com.sun.tools.javac.code.Symbol.ClassSymbol;
import com.sun.tools.javac.code.Symbol.PackageSymbol;
import com.sun.tools.javac.code.Symbol.TypeSymbol;
import com.sun.tools.javac.code.Symbol.TypeVariableSymbol;
import com.sun.tools.javac.code.Symbol.VarSymbol;
import com.sun.tools.javac.code.Symtab;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Type.ArrayType;
import com.sun.tools.javac.code.Type.ClassType;
import com.sun.tools.javac.code.Type.TypeVar;
import com.sun.tools.javac.code.Type.WildcardType;
import com.sun.tools.javac.code.Types;
import com.sun.tools.javac.comp.Enter;
import com.sun.tools.javac.comp.Infer;
import com.sun.tools.javac.main.JavaCompiler;
import com.sun.tools.javac.tree.JCTree.JCCompilationUnit;
import com.sun.tools.javac.tree.JCTree.JCExpression;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import com.sun.tools.javac.util.Names;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/// A context representing all the dependencies necessary to reconstruct a pretty-printable source
/// tree from a `UTree` based on a set of substitutions.
///
/// @author Louis Wasserman
public final class Inliner {
  private final Context context;
  private final Set<String> importsToAdd;
  private final Set<String> staticImportsToAdd;
  public final Bindings bindings;

  private final Map<String, TypeVar> typeVarCache;
  private final Map<ULocalVarIdent.Key, Name> introducedNames;
  private ImportPolicy importPolicy = ImportPolicy.IMPORT_TOP_LEVEL;
  private final JCCompilationUnit compilationUnit;
  private final @Nullable TreePath path;
  private @Nullable Set<String> unavailableNames;

  Inliner(Context context, Bindings bindings, JCCompilationUnit compilationUnit) {
    this(context, bindings, compilationUnit, /* path= */ null);
  }

  Inliner(
      Context context,
      Bindings bindings,
      JCCompilationUnit compilationUnit,
      @Nullable TreePath path) {
    this.context = checkNotNull(context);
    this.bindings = Bindings.create(bindings);
    this.importsToAdd = Sets.newHashSet();
    this.staticImportsToAdd = Sets.newHashSet();
    this.typeVarCache = Maps.newHashMap();
    this.introducedNames = Maps.newHashMap();
    this.compilationUnit = checkNotNull(compilationUnit);
    this.path = path;
  }

  public void addImport(String qualifiedImport) {
    if (!qualifiedImport.startsWith("java.lang")) {
      importsToAdd.add(qualifiedImport);
    }
  }

  public void addStaticImport(String qualifiedImport) {
    staticImportsToAdd.add(qualifiedImport);
  }

  public ClassSymbol resolveClass(CharSequence qualifiedClass)
      throws CouldNotResolveImportException {
    ClassSymbol classSymbol =
        Unifier.resolveClassOrNull(JavaCompiler.instance(context), symtab(), qualifiedClass);
    if (classSymbol == null) {
      throw new CouldNotResolveImportException(qualifiedClass);
    }
    return classSymbol;
  }

  public Context getContext() {
    return context;
  }

  public JCCompilationUnit compilationUnit() {
    return compilationUnit;
  }

  /// Returns the path to the location where the inlined code will be placed, if known. This can be
  /// used to check which names are in scope at that location.
  @Nullable TreePath path() {
    return path;
  }

  public PackageSymbol packageSymbol() {
    return checkNotNull(compilationUnit.packge);
  }

  public Types types() {
    return Types.instance(context);
  }

  public Symtab symtab() {
    return Symtab.instance(context);
  }

  public Enter enter() {
    return Enter.instance(context);
  }

  public Names names() {
    return Names.instance(context);
  }

  public TreeMaker maker() {
    return TreeMaker.instance(context);
  }

  public Infer infer() {
    return Infer.instance(context);
  }

  public ImportPolicy importPolicy() {
    return importPolicy;
  }

  public void setImportPolicy(ImportPolicy importPolicy) {
    this.importPolicy = checkNotNull(importPolicy);
  }

  public Name asName(CharSequence str) {
    return names().fromString(str.toString());
  }

  private static final Types.SimpleVisitor<JCExpression, Inliner> INLINE_AS_TREE =
      new Types.SimpleVisitor<JCExpression, Inliner>() {
        @Override
        public JCExpression visitType(Type t, Inliner inliner) {
          return inliner.maker().Type(t);
        }

        @Override
        public JCExpression visitClassType(ClassType type, Inliner inliner) {
          ClassSymbol classSym = (ClassSymbol) type.tsym;
          JCExpression classExpr =
              inliner
                  .importPolicy()
                  .classReference(
                      inliner,
                      ASTHelpers.outermostClass(classSym).getQualifiedName().toString(),
                      classSym.getQualifiedName().toString());
          List<JCExpression> argExprs = List.nil();
          for (Type argType : type.getTypeArguments()) {
            argExprs = argExprs.append(visit(argType, inliner));
          }
          return argExprs.isEmpty() ? classExpr : inliner.maker().TypeApply(classExpr, argExprs);
        }

        @Override
        public JCExpression visitWildcardType(WildcardType type, Inliner inliner) {
          TreeMaker maker = inliner.maker();
          return maker.Wildcard(maker.TypeBoundKind(type.kind), visit(type.type, inliner));
        }

        @Override
        public JCExpression visitArrayType(ArrayType type, Inliner inliner) {
          return inliner.maker().TypeArray(visit(type.getComponentType(), inliner));
        }
      };

  /// Inlines the syntax tree representing the specified type.
  public JCExpression inlineAsTree(Type type) {
    return INLINE_AS_TREE.visit(type, this);
  }

  public <V> V getBinding(Bindings.Key<V> key) {
    V value = bindings.getBinding(key);
    if (value == null) {
      throw new IllegalStateException("No binding for " + key);
    }
    return value;
  }

  public <V> Optional<V> getOptionalBinding(Bindings.Key<V> key) {
    return Optional.ofNullable(bindings.getBinding(key));
  }

  /// Returns the name that the specified identifier has in the inlined code.
  ///
  /// If it's a bound variable, that's the name used in the matched code. If it's a variable
  /// introduced by the `@AfterTemplate`, that's the name picked by [#declareLocalVariable].
  /// Otherwise, as for `this` or an inherited field, the identifier is kept.
  Name localVariableName(ULocalVarIdent.Key key) {
    LocalVarBinding binding = bindings.getBinding(key);
    if (binding != null) {
      return binding.getName();
    }
    // TODO: Keep the name if this is an inherited field rather than the introduced variable.
    Name introducedName = introducedNames.get(key);
    return introducedName != null ? introducedName : asName(key.getIdentifier());
  }

  /// Declares a variable introduced by the `@AfterTemplate`. It keeps its name unless that could
  /// clash with another variable, in which case a numeric suffix is added.
  Name declareLocalVariable(ULocalVarIdent.Key key) {
    return introducedNames.computeIfAbsent(key, k -> asName(availableName(k.getIdentifier())));
  }

  private String availableName(String name) {
    if (unavailableNames == null) {
      unavailableNames = findUnavailableNames();
    }
    String result = name;
    for (int i = 2; !unavailableNames.add(result); i++) {
      result = name + i;
    }
    return result;
  }

  /// Returns the names that variables introduced by the `@AfterTemplate` shouldn't have:
  ///
  /// - Those of variables referenced or declared by bound code. If inlined in the scope of an
  ///   introduced variable with the same name, that code would refer to the wrong variable or not
  ///   compile. (Whether it's inlined there isn't checked.)
  /// - Those of local variables that may be in scope at the replacement site, as they can't be
  ///   redeclared. Fields may be shadowed.
  private Set<String> findUnavailableNames() {
    Set<String> names = new HashSet<>();
    TreeScanner<Void, Void> scanner =
        new TreeScanner<>() {
          @Override
          public Void visitIdentifier(IdentifierTree tree, Void unused) {
            if (ASTHelpers.getSymbol(tree) instanceof VarSymbol) {
              names.add(tree.getName().toString());
            }
            return null;
          }

          @Override
          public Void visitVariable(VariableTree tree, Void unused) {
            names.add(tree.getName().toString());
            return super.visitVariable(tree, null);
          }
        };
    for (Object binding : bindings.asMap().values()) {
      switch (binding) {
        case Tree tree -> scanner.scan(tree, null);
        case Iterable<?> trees -> scanner.scan(Iterables.filter(trees, Tree.class), null);
        case LocalVarBinding variable -> names.add(variable.getName().toString());
        default -> {}
      }
    }
    if (path != null) {
      ImmutableSet<Tree> enclosingTrees = ImmutableSet.copyOf(path);
      new TreeScanner<Void, Void>() {
        @Override
        public Void scan(Tree tree, Void unused) {
          return opensScope(tree) && !enclosingTrees.contains(tree) ? null : super.scan(tree, null);
        }

        @Override
        public Void visitVariable(VariableTree tree, Void unused) {
          if (!ASTHelpers.getSymbol(tree).getKind().isField()) {
            names.add(tree.getName().toString());
          }
          return super.visitVariable(tree, null);
        }
      }.scan(compilationUnit, null);
    }
    names.remove(""); // Unnamed variables don't clash.
    return names;
  }

  /// Returns whether variables declared in the specified tree are never in scope outside of it. Not
  /// all such trees are recognized, which at worst causes a needless rename.
  private static boolean opensScope(Tree tree) {
    return tree instanceof BlockTree
        || tree instanceof CatchTree
        || tree instanceof EnhancedForLoopTree
        || tree instanceof LambdaExpressionTree
        || tree instanceof MethodTree;
  }

  public <R> com.sun.tools.javac.util.List<R> inlineList(
      Iterable<? extends Inlineable<? extends R>> elements) throws CouldNotResolveImportException {
    ListBuffer<R> result = new ListBuffer<>();
    for (Inlineable<? extends R> e : elements) {
      if (e instanceof URepeated repeated) {
        // URepeated is bound to a list of expressions.
        for (JCExpression expr : getBinding(repeated.key())) {
          @SuppressWarnings("unchecked")
          // URepeated is an Inlineable<JCExpression>, so if e is also an Inlineable<? extends R>,
          // then R must be ? super JCExpression.
          R r = (R) expr;
          result.append(r);
        }
      } else {
        result.append(e.inline(this));
      }
    }
    return result.toList();
  }

  public ImmutableSet<String> getImportsToAdd() {
    return ImmutableSet.copyOf(importsToAdd);
  }

  public ImmutableSet<String> getStaticImportsToAdd() {
    return ImmutableSet.copyOf(staticImportsToAdd);
  }

  public TypeVar inlineAsVar(UTypeVar var) throws CouldNotResolveImportException {
    /*
     * In order to handle recursively bounded type variables without a stack overflow,
     * we first cache a type var with no bounds, then we inline the bounds.
     */
    TypeVar typeVar = typeVarCache.get(var.getName());
    if (typeVar != null) {
      return typeVar;
    }
    Name name = asName(var.getName());
    TypeSymbol sym = new TypeVariableSymbol(0, name, null, symtab().noSymbol);
    typeVar = new TypeVar(sym, /* bound= */ null, /* lower= */ symtab().botType);
    sym.type = typeVar;
    typeVarCache.put(var.getName(), typeVar);
    // Any recursive uses of var will point to the same TypeVar object generated above.
    typeVar.setUpperBound(var.getUpperBound().inline(this));
    typeVar.lower = var.getLowerBound().inline(this);
    return typeVar;
  }

  Type inlineTypeVar(UTypeVar var) throws CouldNotResolveImportException {
    Optional<TypeWithExpression> typeVarBinding = getOptionalBinding(var.key());
    if (typeVarBinding.isPresent()) {
      return typeVarBinding.get().type();
    } else {
      return inlineAsVar(var);
    }
  }
}
