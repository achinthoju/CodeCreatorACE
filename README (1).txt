ESB SUPPORT - plain Java (no Spring, no Maven)
==============================================

Needs: Java 11 or newer (JDK) + 2 jars in the lib folder:
  ojdbc11.jar (or ojdbc8.jar)   Oracle JDBC driver   - DB Logs / Query Library
  jsch-0.2.x.jar                SSH library          - ESB Admin
                                Maven Central: com.github.mwiede : jsch

FOLDER
  ESBSupport\
    EsbSupportServer.java   <- web server, DB Logs, Query Library
    EsbAdmin.java           <- ESB Admin tab: SSH, MQ, ACE, queues, deploy, logs
    esb-support.html        <- DB Logs + Query Library page
    esb-admin.html          <- ESB Admin page
    run.bat                 <- compile + start (rename run.txt to run.bat)
    lib\                    <- the 2 jars
    build\  config\  logs\  <- created automatically

STEPS
  1. Put the files in one folder and the 2 jars in lib
  2. Double-click run.bat
     - first time: creates config\esb-support.properties and stops
     - ESB Admin section is added to the same file automatically
  3. Fill in db.* lines (Oracle) and admin.* lines (Linux servers, paths, queue templates)
  4. Double-click run.bat again -> http://localhost:8081/  (DB Logs + Query Library)
     ESB Admin: http://localhost:8081/esb-admin.html, or its own port if admin.server.port is set
     Both use the same config file and the same run.bat.

NOTHING CONFIDENTIAL IS IN THE CODE
  Hosts, users, passwords, paths, queue name patterns, backout queue, MQ group and
  all mqsi / MQ command formats live in config\esb-support.properties.
  Any value can be ${ENV_VAR} to read a Windows environment variable.
  Keep the config folder private: do not email or commit it.

ESB ADMIN SAFETY
  - Start / Stop / Deploy / Create queues always ask for confirmation
  - Node, server, app and queue names are checked before any command is built
  - Existing queues are never replaced unless you tick REPLACE
  - Risky commands in the Command box ask first (admin.exec.confirm-pattern)
  - Every command is written to logs\esb-support-<date>.log
