package foo;

import bar.Bar;

/** Returns Bar in a public method — leaks bar into the ABI. */
public class Lib {
  public Bar get() { return new Bar("hello"); }
}
