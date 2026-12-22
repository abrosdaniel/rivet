package dev.abros.rivet.api;

import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Standalone baseline reader; accepts separately compiled historical API classes. */
public final class ApiAbiSnapshot {
    public static Set<String> read(Path classes, ClassLoader loader) throws Exception {
        var result = new TreeSet<String>();
        try (var paths = Files.walk(classes.resolve("dev/abros/rivet/api"))) {
            for (var path : paths.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                String name = classes.relativize(path).toString().replace('\\', '/').replace('/', '.').replaceAll("\\.class$", "");
                var type = Class.forName(name, false, loader);
                if (!Modifier.isPublic(type.getModifiers())) continue;
                result.add("class " + name + " " + Modifier.toString(type.getModifiers())
                        + " extends " + (type.getSuperclass() == null ? "-" : type.getSuperclass().getName())
                        + " implements " + Arrays.stream(type.getInterfaces()).map(Class::getName).sorted().collect(Collectors.joining(",")));
                for (var constructor : type.getDeclaredConstructors()) if (visible(constructor.getModifiers()))
                    result.add("constructor " + name + " " + constructor.toGenericString() + " "
                            + MethodType.methodType(void.class, constructor.getParameterTypes()).descriptorString());
                for (var method : type.getDeclaredMethods()) if (visible(method.getModifiers()))
                    result.add("method " + name + " " + method.toGenericString() + " "
                            + MethodType.methodType(method.getReturnType(), method.getParameterTypes()).descriptorString());
                for (var field : type.getDeclaredFields()) if (visible(field.getModifiers()))
                    result.add("field " + name + " " + field.toGenericString() + " " + field.getType().descriptorString());
            }
        }
        return result;
    }

    private static boolean visible(int modifiers) { return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers); }

    public static void main(String[] args) throws Exception {
        var classes = Path.of(args[0]);
        try (var loader = new URLClassLoader(new java.net.URL[]{classes.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            for (String row : read(classes, loader)) System.out.println(row);
        }
    }
}
