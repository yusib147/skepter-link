#!/bin/bash
cd ~/workspace/skepter-link-android/android
export JAVA_HOME=~/tools/jdk21
export PATH=$JAVA_HOME/bin:$PATH
export GRADLE_USER_HOME=~/tools/gradle-home
PROXY_PASS=$(echo "$https_proxy" | sed -E 's#^http://[^:]+:([^@]+)@.*#\1#')
export JAVA_TOOL_OPTIONS="-Dhttps.proxyHost=hatch-egress-proxy -Dhttps.proxyPort=3128 -Dhttps.proxyUser=hatch-runtime -Dhttps.proxyPassword=$PROXY_PASS -Dhttp.proxyHost=hatch-egress-proxy -Dhttp.proxyPort=3128 -Dhttp.proxyUser=hatch-runtime -Dhttp.proxyPassword=$PROXY_PASS -Djavax.net.ssl.trustStore=$HOME/tools/truststore.jks -Djavax.net.ssl.trustStorePassword=changeit -Djava.net.preferIPv4Stack=true"
export GRADLE_OPTS="-Xmx1024m -Dfile.encoding=UTF-8 -Djava.net.preferIPv4Stack=true"
./gradlew "$@"
