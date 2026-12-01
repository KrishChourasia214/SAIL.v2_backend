cd "C:\Program Files\SAIL_2.0\sail-backend-main"
$env:JAVA_HOME = "$env:TEMP\jdk-17.0.13+11"
$env:PATH = "$env:JAVA_HOME\bin;$env:TEMP\apache-maven-3.9.9\bin;$env:TEMP\gradle-8.10.2\bin;$env:PATH"
mvn dependency:build-classpath -Dmdep.outputFile=classpath.txt