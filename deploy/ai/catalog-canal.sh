#!/bin/bash
set -eu
umask 077
cd /home/admin/canal-server
[[ "${AI_CANAL_PASSWORD:-}" =~ ^[0-9A-Fa-f]{32}$ ]] || exit 1
# Generate only non-secret global options from the image's defaults.
cp conf/canal.properties /tmp/catalog.properties
cat >> /tmp/catalog.properties <<'EOF'

canal.serverMode=rocketMQ
canal.conf.dir=/home/admin/canal-server/conf
canal.file.data.dir=/home/admin/canal-server/conf
canal.destinations=example
canal.auto.scan=false
canal.instance.filter.query.dcl=true
canal.instance.filter.query.ddl=true
canal.instance.filter.query.dml=true
canal.instance.memory.buffer.size=4096
canal.instance.parser.parallelThreadSize=2
canal.instance.tsdb.enable=false
canal.mq.flatMessage=true
canal.mq.canalBatchSize=50
canal.mq.canalGetTimeout=100
rocketmq.producer.group=lc-catalog-canal
rocketmq.namesrv.addr=namesrv:9876
rocketmq.retry.times.when.send.failed=3
rocketmq.vip.channel.enabled=false
EOF
# Persist the cursor only. Avoid TSDB's all-schema snapshot for a table-scoped account.
cat > /tmp/catalog-instance.properties <<EOF
canal.instance.master.address=mysql:3306
canal.instance.mysql.slaveId=81027
canal.instance.dbUsername=lc_catalog_cdc
canal.instance.dbPassword=$AI_CANAL_PASSWORD
canal.instance.connectionCharset=UTF-8
canal.instance.tsdb.enable=false
canal.instance.filter.regex=ai_campaign_db[.]ai_application,ai_campaign_db[.]application_model,ai_campaign_db[.]credit_package,ai_creation_db[.]creation_template,ai_creation_db[.]template_head
canal.mq.topic=ai-catalog-cdc
canal.mq.partition=0
EOF
unset AI_CANAL_PASSWORD
ln -sf /tmp/catalog-instance.properties conf/example/instance.properties
cd bin
exec java -Xms128m -Xmx384m -Dfile.encoding=UTF-8 -Djava.net.preferIPv4Stack=true \
  -Dlogback.configurationFile="$PWD/../conf/logback.xml" -Dcanal.conf=/tmp/catalog.properties \
  -cp ".:../conf:../lib/*" com.alibaba.otter.canal.deployer.CanalLauncher
