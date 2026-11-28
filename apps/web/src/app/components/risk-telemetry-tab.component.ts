import { CommonModule } from '@angular/common';
import { Component, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { PortalStateService } from '../portal-state.service';

@Component({
  selector: 'app-risk-telemetry-tab',
  standalone: true,
  imports: [CommonModule, FormsModule],
  templateUrl: './risk-telemetry-tab.component.html',
})
export class RiskTelemetryTabComponent {
  readonly state = inject(PortalStateService);
}
