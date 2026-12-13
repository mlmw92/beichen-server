package com.inspur.beichen.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReportPayloadDecodeTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void distinguishesNullFromEmptyArray() throws Exception {
        ReportPayload p = om.readValue("""
                {"node":"h1","metrics":[],"processes":null,"listeners":[],"firewallRules":[],"guardRisks":[]}
                """, ReportPayload.class);
        assertNull(p.processes);
        assertNotNull(p.listeners);
        assertEquals(0, p.listeners.size());
        assertEquals(0, p.firewallRules.size());
        assertEquals(0, p.guardRisks.size());
    }

    @Test
    void readsUint64BeyondLongMax() throws Exception {
        ReportPayload p = om.readValue("""
                {"node":"h1","metrics":[],"processes":[{"pid":1,"name":"java","memBytes":18446744073709551615}],
                 "hostInfo":{"memoryTotal":18446744073709551615}}
                """, ReportPayload.class);
        assertEquals(new BigInteger("18446744073709551615"), p.processes.get(0).memBytes);
        assertEquals(new BigInteger("18446744073709551615"), p.hostInfo.memoryTotal);
    }

    @Test
    void readsMongoInstancesByJsonPropertyName() throws Exception {
        ReportPayload p = om.readValue("""
                {"node":"h1","metrics":[],"mongoInstances":[{"instance":"10.0.0.1:27017","up":true}]}
                """, ReportPayload.class);
        assertEquals(1, p.mongoInstances.size());
        assertEquals("10.0.0.1:27017", p.mongoInstances.get(0).instance);
    }

    @Test
    void ignoresUnknownFields() throws Exception {
        ReportPayload p = om.readValue("""
                {"node":"h1","metrics":[],"unknownFutureField":{"x":1}}
                """, ReportPayload.class);
        assertEquals("h1", p.node);
    }

    @Test
    void decodesAllFifteenMiddlewareListsAndSecurityContainerFields() throws Exception {
        ReportPayload p = om.readValue("""
                {
                  "node":"h1","metrics":[],
                  "redisInstances":[{"instance":"r:6379","up":true}],
                  "mysqlInstances":[{"instance":"m:3306","up":true}],
                  "postgresInstances":[{"instance":"p:5432","up":true}],
                  "nginxInstances":[{"instance":"n:80","up":true}],
                  "kafkaInstances":[{"instance":"k:9092","up":true}],
                  "dockerInstances":[{"instance":"c1","up":true}],
                  "rocketmqInstances":[{"instance":"rm:9876","up":true}],
                  "k8sInstances":[{"instance":"https://k:6443","up":true}],
                  "mongoInstances":[{"instance":"mongo:27017","up":true}],
                  "fastdfsInstances":[{"instance":"f:22122","up":true}],
                  "rabbitmqInstances":[{"instance":"mq:15672","up":true}],
                  "elasticsearchInstances":[{"instance":"http://es:9200","up":true}],
                  "clickhouseInstances":[{"instance":"ch:8123","up":true}],
                  "nacosInstances":[{"instance":"nc:8848","up":true}],
                  "zookeeperInstances":[{"instance":"zk:2181","up":true}],
                  "securityEvents":[{"id":"e1","category":"ssh","severity":"warning","timestamp":1,"detail":{"k":"v"}}],
                  "securityBaseline":{"score":88.5,"checkedAt":2,"items":[{"key":"ssh_root_login","pass":false}]},
                  "defenseStatus":{"installed":true,"running":true,"jailed":true},
                  "defenseResult":{"commandId":"d1","state":"succeeded","updatedAt":3},
                  "k8sPods":[{"cluster":"https://k:6443","namespace":"ns","name":"p1","ready":1,"total":1}],
                  "k8sWorkloads":[{"cluster":"https://k:6443","namespace":"ns","kind":"deployment","name":"w1"}],
                  "k8sServices":[{"cluster":"https://k:6443","namespace":"ns","name":"s1","backendPods":["p1"]}],
                  "k8sPodsTruncated":true
                }
                """, ReportPayload.class);
        assertEquals(1, p.redisInstances.size());
        assertEquals(1, p.mysqlInstances.size());
        assertEquals(1, p.postgresInstances.size());
        assertEquals(1, p.nginxInstances.size());
        assertEquals(1, p.kafkaInstances.size());
        assertEquals(1, p.dockerInstances.size());
        assertEquals(1, p.rocketmqInstances.size());
        assertEquals(1, p.k8sInstances.size());
        assertEquals(1, p.mongoInstances.size());
        assertEquals(1, p.fastdfsInstances.size());
        assertEquals(1, p.rabbitmqInstances.size());
        assertEquals(1, p.elasticsearchInstances.size());
        assertEquals(1, p.clickhouseInstances.size());
        assertEquals(1, p.nacosInstances.size());
        assertEquals(1, p.zookeeperInstances.size());
        assertEquals("v", p.securityEvents.get(0).detail.get("k"));
        assertEquals(88.5, p.securityBaseline.score);
        assertEquals("succeeded", p.defenseResult.state);
        assertEquals("p1", p.k8sPods.get(0).name);
        assertEquals("deployment", p.k8sWorkloads.get(0).kind);
        assertEquals("p1", p.k8sServices.get(0).backendPods.get(0));
        assertTrue(p.k8sPodsTruncated);
    }
}
