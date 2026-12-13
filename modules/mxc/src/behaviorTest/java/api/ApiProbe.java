import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Executable;
import java.lang.reflect.Modifier;
import java.lang.reflect.TypeVariable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Collectors;

/** Emits the consumer-visible declarations of classes loaded from the candidate JAR. */
public final class ApiProbe {
  /** Prevents construction of the standalone public signature probe. */
  private ApiProbe() {}

  /** Renders an annotated reflection type using source style nested class separators. */
  private static String type(AnnotatedType type) {
    return type.toString().replace('$', '.');
  }

  /** Renders an ordered list of annotated types as a signature fragment. */
  private static String types(AnnotatedType[] types) {
    return Arrays.stream(types).map(ApiProbe::type).collect(Collectors.joining(", "));
  }

  /** Renders type variables and their nontrivial annotated upper bounds. */
  private static String variables(TypeVariable<?>[] variables) {
    if (variables.length == 0) return "";
    return Arrays.stream(variables)
        .map(variable -> {
          String bounds = Arrays.stream(variable.getAnnotatedBounds())
              .map(ApiProbe::type).collect(Collectors.joining(" & "));
          return variable.getName() + (bounds.equals("java.lang.Object") ? "" : " extends " + bounds);
        })
        .collect(Collectors.joining(", ", "<", ">"));
  }

  /** Renders the parameter and exception signature of a reflected method or constructor. */
  private static String arguments(Executable member) {
    String parameters = types(member.getAnnotatedParameterTypes());
    if (member.isVarArgs()) parameters = parameters.replaceFirst("\\[\\]$", "...");
    String exceptions = types(member.getAnnotatedExceptionTypes());
    return "(" + parameters + ")" + (exceptions.isEmpty() ? "" : " throws " + exceptions);
  }

  /** Reports whether the declaration has public or protected visibility. */
  private static boolean exposed(int modifiers) {
    return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
  }

  /** Renders the type declaration including inheritance, interfaces and sealed modifiers. */
  private static String header(Class<?> owner) {
    StringBuilder text = new StringBuilder();
    int modifiers = owner.getModifiers();
    if (Modifier.isPublic(modifiers)) text.append("public ");
    if (owner.isMemberClass() && !Modifier.isStatic(modifiers)) text.append("inner ");
    if (owner.isSealed()) text.append("sealed ");
    if (owner.isInterface()) {
      text.append("interface ");
    } else if (owner.isEnum()) {
      text.append("enum ");
    } else if (owner.isRecord()) {
      text.append("record ");
    } else {
      if (Modifier.isAbstract(modifiers)) text.append("abstract ");
      if (Modifier.isFinal(modifiers)) text.append("final ");
      text.append("class ");
    }
    text.append(owner.getSimpleName()).append(variables(owner.getTypeParameters()));
    if (owner.isRecord()) {
      text.append(Arrays.stream(owner.getRecordComponents())
          .map(component -> type(component.getAnnotatedType()) + " " + component.getName())
          .collect(Collectors.joining(", ", "(", ")")));
    }
    if (!owner.isRecord() && !owner.isEnum() && owner.getSuperclass() != null
        && owner.getSuperclass() != Object.class) {
      text.append(" extends ").append(type(owner.getAnnotatedSuperclass()));
    }
    if (owner.getInterfaces().length != 0) {
      text.append(owner.isInterface() ? " extends " : " implements ");
      text.append(types(owner.getAnnotatedInterfaces()));
    }
    if (owner.isSealed()) {
      text.append(" permits ").append(Arrays.stream(owner.getPermittedSubclasses())
          .map(Class::getCanonicalName).collect(Collectors.joining(", ")));
    }
    return text.toString();
  }

  /** Emits a line identifying the declaration kind, owning type and source signature. */
  private static void row(Class<?> owner, String kind, String declaration) {
    System.out.println(kind + "|" + owner.getCanonicalName() + "|" + declaration);
  }

  /**
   * Reflects the catalogued types and emits their externally visible declarations and nullness metadata.
   */
  public static void main(String[] args) throws Exception {
    for (String name : Files.readAllLines(Path.of(args[0]))) {
      Class<?> owner = Class.forName(name, false, ApiProbe.class.getClassLoader());
      if (!owner.getPackage().isAnnotationPresent(org.jspecify.annotations.NullMarked.class)) {
        throw new AssertionError("Missing @NullMarked on " + owner.getPackageName());
      }
      row(owner, "type", header(owner));
      for (var constructor : owner.getDeclaredConstructors()) {
        if (exposed(constructor.getModifiers()) && !constructor.isSynthetic()) {
          String modifiers = Modifier.toString(constructor.getModifiers() & Modifier.constructorModifiers());
          row(owner, "constructor", modifiers + " " + variables(constructor.getTypeParameters())
              + owner.getSimpleName() + arguments(constructor));
        }
      }
      for (var method : owner.getDeclaredMethods()) {
        if (exposed(method.getModifiers()) && !method.isSynthetic()) {
          int modifiers = method.getModifiers() & Modifier.methodModifiers();
          // The catalog describes interface instance signatures, including shared default bodies.
          if (owner.isInterface()) modifiers &= ~Modifier.ABSTRACT;
          String declaration = Modifier.toString(modifiers) + " "
              + variables(method.getTypeParameters()) + type(method.getAnnotatedReturnType())
              + " " + method.getName() + arguments(method);
          row(owner, "method", declaration);
        }
      }
      for (var field : owner.getDeclaredFields()) {
        if (exposed(field.getModifiers()) && !field.isSynthetic()) {
          row(owner, field.isEnumConstant() ? "enum_constant" : "constant",
              Modifier.toString(field.getModifiers() & Modifier.fieldModifiers())
                  + " " + type(field.getAnnotatedType()) + " " + field.getName());
        }
      }
    }
  }
}
