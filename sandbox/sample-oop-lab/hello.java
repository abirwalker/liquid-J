import java.util.Scanner; // 1. Import the Scanner class

public class hello {
    public static void main(String[] args) {
        // 2. Create a Scanner object
        Scanner scanner = new Scanner(System.in);

        // Read a full line of text (String)
        System.out.print("Enter your name: ");
        String name = scanner.nextLine();

        // Read an integer (int)
        System.out.print("Enter your age: ");
        int age = scanner.nextInt();

        // Read a decimal number (double)
        System.out.print("Enter your GPA: ");
        double gpa = scanner.nextDouble();

        // Output the collected input
        System.out.println("\nName: " + name);
        System.out.println("Age: " + age);
        System.out.println("GPA: " + gpa);

        // 3. Close the scanner when finished
        scanner.close();
    }
}
