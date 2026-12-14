package edu.mcw.rgd.dataload;

import edu.mcw.rgd.process.Utils;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.core.io.FileSystemResource;

/**
 * @author mtutaj
 * @since 3/21/12
 */
public class CtdManager {

    private CtdImporter importer;

    public static void main(String[] args) throws Exception {

        Logger log = LogManager.getLogger("status");
        long time0 = System.currentTimeMillis();

        try {
            DefaultListableBeanFactory bf = new DefaultListableBeanFactory();
            new XmlBeanDefinitionReader(bf).loadBeanDefinitions(new FileSystemResource("properties/AppConfigure.xml"));
            CtdManager manager = (CtdManager) (bf.getBean("manager"));

            // run CTD importer
            manager.getImporter().run();
        } catch( Exception e ) {
            Utils.printStackTrace(e, log);
            log.info("=== FAILED === elapsed time: " + Utils.formatElapsedTime(time0, System.currentTimeMillis()));
            throw e;
        }
    }

    public CtdImporter getImporter() {
        return importer;
    }

    public void setImporter(CtdImporter importer) {
        this.importer = importer;
    }
}
