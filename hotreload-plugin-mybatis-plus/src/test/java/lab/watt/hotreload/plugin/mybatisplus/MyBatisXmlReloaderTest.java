package lab.watt.hotreload.plugin.mybatisplus;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MyBatisXmlReloaderTest {

    @Test
    void extractsNamespaceFromMapperXml() {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"lab.watt.demo.UserMapper\">\n"
                + "    <select id=\"findTag\" resultType=\"string\">select 'v1'</select>\n"
                + "</mapper>";
        assertEquals("lab.watt.demo.UserMapper", MyBatisXmlReloader.extractNamespace(xml));
    }

    @Test
    void extractsSingleQuotedNamespace() {
        assertEquals("x.Y", MyBatisXmlReloader.extractNamespace("<mapper namespace='x.Y'></mapper>"));
    }

    @Test
    void ignoresNonMapperXml() {
        assertNull(MyBatisXmlReloader.extractNamespace("<beans></beans>"));
        assertNull(MyBatisXmlReloader.extractNamespace("<configuration/>"));
        assertNull(MyBatisXmlReloader.extractNamespace("<mapper></mapper>"));
    }

    @Test
    void ignoresNamespaceInsideComment() {
        String xml = "<!-- <mapper namespace=\"comment.Ns\"> -->\n<mapper namespace=\"real.Ns\"/>";
        assertEquals("real.Ns", MyBatisXmlReloader.extractNamespace(xml));
    }
}
