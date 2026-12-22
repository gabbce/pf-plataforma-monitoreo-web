package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.nio.file.Path;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class StationAuxiliaryApplication {

	public static void main(String[] args) throws Exception {
		if (args.length > 0 && args[0].equals("provision-storage")) {
			if (args.length != 4) {
				throw new IllegalArgumentException("Usage: provision-storage <path> <instance> <producer>");
			}
			new SqliteDatabase(Path.of(args[1]), args[2], args[3]).provision();
			return;
		}
		SpringApplication.run(StationAuxiliaryApplication.class, args);
	}

}
