import { bootstrapApplication } from '@angular/platform-browser';
import { provideHttpClient } from '@angular/common/http';
import { AppComponent } from './app/app.component';
import { provideGameApi } from './app/game-api.service';

bootstrapApplication(AppComponent, {
  providers: [provideHttpClient(), provideGameApi()]
}).catch((error: unknown) => console.error(error));
