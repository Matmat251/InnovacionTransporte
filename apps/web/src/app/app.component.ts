import { CommonModule } from '@angular/common';
import { Component, OnInit, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { FleetTabComponent } from './components/fleet-tab.component';
import { LoginViewComponent } from './components/login-view.component';
import { ParcelsTabComponent } from './components/parcels-tab.component';
import { ReportsTabComponent } from './components/reports-tab.component';
import { RiskTelemetryTabComponent } from './components/risk-telemetry-tab.component';
import { SalesTabComponent } from './components/sales-tab.component';
import { PortalStateService } from './portal-state.service';

@Component({
  selector: 'app-root',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    LoginViewComponent,
    RiskTelemetryTabComponent,
    SalesTabComponent,
    ParcelsTabComponent,
    FleetTabComponent,
    ReportsTabComponent,
  ],
  templateUrl: './app.component.html',
})
export class AppComponent implements OnInit {
  readonly state = inject(PortalStateService);

  ngOnInit(): void {
    this.state.initSession();
  }
}
