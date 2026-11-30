# 示例实训指导（Java · 类与对象）

## 第 1 步：运行示例类

保存为 `Main.java`，编译并运行。

```java
public class Main {
    public static void main(String[] args) {
        Student s = new Student("张三", 90);
        s.show();
    }
}
class Student {
    String name;
    int score;
    Student(String name, int score) {
        this.name = name;
        this.score = score;
    }
    void show() {
        System.out.println(name + ": " + score);
    }
}
```

```sh
javac Main.java && java Main
```

**验证点**：输出 `张三: 90`。

## 第 2 步：添加方法判断是否及格

给 `Student` 类加一个 `isPass()` 方法，返回是否 ≥ 60 分，并在 main 中输出。

```java
public class Main {
    public static void main(String[] args) {
        Student s = new Student("李四", 58);
        System.out.println(s.isPass());
    }
}
class Student {
    String name;
    int score;
    Student(String name, int score) { this.name = name; this.score = score; }
    boolean isPass() { return score >= 60; }
}
```

**验证点**：输出 `false`。

## 第 3 步：统计平均分

用对象数组保存 3 个学生，计算平均分并输出。

```java
public class Main {
    public static void main(String[] args) {
        Student[] arr = { new Student("a", 80), new Student("b", 90), new Student("c", 100) };
        int sum = 0;
        for (Student s : arr) sum += s.score;
        System.out.println(sum / arr.length);
    }
}
class Student {
    String name;
    int score;
    Student(String name, int score) { this.name = name; this.score = score; }
}
```

**验证点**：输出 `90`。

## 完成目标

掌握 Java 类定义、构造方法、实例方法，以及 `javac/java` 编译运行流程。